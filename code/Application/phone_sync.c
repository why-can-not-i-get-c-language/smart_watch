#include "phone_sync.h"
#include "ble_protocol.h"
#include "ble_link.h"
#include "board_port.h"
#include "uart_port.h"
#include "time_service.h"
#include "pedometer.h"
#include "mpu6050.h"
#include "battery_adc.h"
#include "settings.h"
#include "record_store.h"
#include "health.h"
#include "max30102.h"
#include "battery_service.h"
#include "safety.h"
#include "ota.h"
#include <math.h>
#include <string.h>
#include <limits.h>

enum { CMD_INFO = 1, CMD_STATUS = 2, CMD_TIME = 3, CMD_GET_SETTINGS = 4, CMD_SET_SETTINGS = 5,
       CMD_HISTORY = 6, CMD_HEALTH = 7, CMD_EVENTS = 8, CMD_ACK = 9,
       CMD_EVENT_CANCEL = 10, CMD_SERVICES = 11, CMD_OTA_QUERY = 0x10,
       CMD_OTA_BEGIN = 0x11, CMD_OTA_CHUNK = 0x12, CMD_OTA_FINISH = 0x13, CMD_OTA_ABORT = 0x14 };
enum { OK = 0, BAD_LENGTH, BAD_VALUE, UNSUPPORTED, NOT_READY, IO_ERROR,
       BUSY, SEQ_CONFLICT, REQUEST_EXPIRED, INTERNAL, TIMEOUT, CONFIG_CONFLICT, CURSOR_EXPIRED,
       EPOCH_CHANGED, EVENT_CONFLICT, EVENT_GONE };
enum { DATA_UNSUPPORTED = 0, DATA_MISSING, DATA_VALID, DATA_INVALID, DATA_STALE };
enum { IDLE = 0, EXECUTE, READBACK, SETTINGS_READBACK, HISTORY_READBACK };
#define SETTINGS_REPLY_BYTES 26U
#define SETTINGS_TIMEOUT_MS 3000U
#define HISTORY_HEADER_BYTES 16U
#define HISTORY_RECORD_BYTES 15U
#define HISTORY_PAGE_LIMIT 7U
#define HISTORY_SCAN_LIMIT 32U
#define HISTORY_TIMEOUT_MS 1500U
_Static_assert(1U+HISTORY_HEADER_BYTES+HISTORY_RECORD_BYTES*HISTORY_PAGE_LIMIT<=BLE_PROTOCOL_MAX_PAYLOAD,
               "History page must fit one D3 payload");
#define TX_SLOTS 4U
#define UTC_MIN 946684800UL
#define UTC_MAX 4102444799UL

typedef struct {
    uint8_t bytes[BLE_PROTOCOL_MAX_FRAME];
    size_t length, offset;
} tx_frame_t;
static tx_frame_t tx[TX_SLOTS];
static unsigned tx_head, tx_count;
static ble_protocol_frame_t request;
static uint8_t cached[BLE_PROTOCOL_MAX_FRAME], uid_bytes[12];
static size_t cached_length;
static char firmware_version[32];
static uint8_t firmware_length, phase;
static uint32_t completed_ms, uart_errors, target_utc, last_tx_ms, written_ms;
static bool initialized, cache_present, tx_started;
static phone_sync_state_t state;
static uint32_t settings_started_ms, settings_expected_generation;
static settings_config_t settings_candidate;
static uint8_t history_data[HISTORY_HEADER_BYTES+HISTORY_RECORD_BYTES*HISTORY_PAGE_LIMIT];
static uint32_t history_oldest, history_end, history_cursor, history_started_ms;
static uint8_t history_filter, history_limit, history_count, history_scanned;
#if WATCH_F06_STATUS_SILENCE_TEST
static bool status_silence_test, request_silenced;
static uint32_t status_silence_deadline;
#endif

static void increment(uint32_t *value)
{
    if (*value != UINT32_MAX) { ++*value; }
}

static void put16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8U);
}

static void put32(uint8_t *p, uint32_t v)
{
    for (unsigned i = 0U; i < 4U; ++i) { p[i] = (uint8_t)(v >> (i * 8U)); }
}

static uint32_t get32(const uint8_t *p)
{
    return (uint32_t)p[0] | (uint32_t)p[1] << 8U |
           (uint32_t)p[2] << 16U | (uint32_t)p[3] << 24U;
}

static uint16_t get16(const uint8_t *p)
{
    return (uint16_t)((uint16_t)p[0] | (uint16_t)((uint16_t)p[1] << 8U));
}

static uint8_t wire_error(watch_status_t result)
{
    switch (result) {
    case WATCH_OK: return OK;
    case WATCH_INVALID_ARGUMENT: return BAD_VALUE;
    case WATCH_NOT_IMPLEMENTED: return UNSUPPORTED;
    case WATCH_NOT_READY: return NOT_READY;
    case WATCH_IO_ERROR: case WATCH_INVALID_DATA: return IO_ERROR;
    case WATCH_TIMEOUT: return TIMEOUT;
    default: return INTERNAL;
    }
}

static bool same_request(const ble_protocol_frame_t *a, const ble_protocol_frame_t *b)
{
    return a->kind == b->kind && a->command == b->command &&
           a->sequence == b->sequence && a->session == b->session &&
           a->length == b->length && memcmp(a->payload, b->payload, a->length) == 0;
}

static void enqueue(const uint8_t *bytes, size_t length)
{
    /* 同一完整应答已在发送队列时不重复排队，也不从中间重新起发。 */
    for (unsigned i = 0U; i < tx_count; ++i) {
        tx_frame_t *slot = &tx[(tx_head + i) % TX_SLOTS];
        if (slot->length == length && memcmp(slot->bytes, bytes, length) == 0) { return; }
    }
    if (tx_count == TX_SLOTS) { increment(&state.queue_drops); return; }
    tx_frame_t *slot = &tx[(tx_head + tx_count) % TX_SLOTS];
    memcpy(slot->bytes, bytes, length);
    slot->length = length; slot->offset = 0U;
    ++tx_count;
}

static void temporary_error(const ble_protocol_frame_t *frame, uint8_t error)
{
    /* 有在途执行时保留一个队列槽给最终应答；临时错误不覆盖去重缓存。 */
    if (tx_count >= TX_SLOTS - (phase != IDLE ? 1U : 0U)) {
        increment(&state.queue_drops); return;
    }
    ble_protocol_frame_t reply = {0};
    uint8_t bytes[18]; size_t length = 0U;
    reply.kind = 1U; reply.command = frame->command;
    reply.sequence = frame->sequence; reply.session = frame->session;
    reply.length = 1U; reply.payload[0] = error;
    if (ble_protocol_encode(&reply, bytes, sizeof(bytes), &length) == WATCH_OK) {
        enqueue(bytes, length);
    }
}

static void receive_frame(const ble_protocol_frame_t *frame, void *context)
{
    (void)context;
    if (frame->kind != 0U) { return; }
    increment(&state.received);
    if (frame->session == 0U || frame->sequence == 0U) {
        temporary_error(frame, BAD_VALUE); return;
    }
    bool new_session = frame->session != state.session;
    if (phase != IDLE) {
        if (new_session) {
            temporary_error(frame, frame->command == CMD_INFO && frame->length == 0U &&
                            frame->sequence == 1U ? BUSY : NOT_READY);
        } else if (frame->sequence == request.sequence) {
            if (!same_request(frame, &request)) { temporary_error(frame, SEQ_CONFLICT); }
        } else {
            temporary_error(frame, frame->sequence < request.sequence ? REQUEST_EXPIRED : BUSY);
        }
        return;
    }
    if (new_session) {
        if (frame->command != CMD_INFO) { temporary_error(frame, NOT_READY); return; }
        if (frame->length != 0U) { temporary_error(frame, BAD_LENGTH); return; }
        if (frame->sequence != 1U) { temporary_error(frame, BAD_VALUE); return; }
    } else if (frame->sequence <= state.highest_sequence) {
        if (frame->sequence < state.highest_sequence) {
            temporary_error(frame, REQUEST_EXPIRED);
        } else if (!same_request(frame, &request)) {
            temporary_error(frame, SEQ_CONFLICT);
#if WATCH_F06_STATUS_SILENCE_TEST
        } else if (request_silenced) {
            return;
#endif
        } else if (cache_present && (uint32_t)(board_millis() - completed_ms) <= 30000U) {
            enqueue(cached, cached_length); increment(&state.replays);
        } else {
            temporary_error(frame, REQUEST_EXPIRED);
        }
        return;
    }
    /* 受理前保证最终应答有空间，队列满时无副作用、不消耗序号。 */
    if (tx_count >= TX_SLOTS - 1U) { temporary_error(frame, BUSY); return; }
    request = *frame;
    state.session = frame->session;
    state.highest_sequence = frame->sequence;
    cache_present = false;
#if WATCH_F06_STATUS_SILENCE_TEST
    request_silenced = status_silence_test && frame->command == CMD_STATUS && frame->length == 0U;
    if (request_silenced) {
        increment(&state.accepted);
        return;
    }
    request_silenced = false;
#endif
    phase = EXECUTE;
    increment(&state.accepted);
}

static void finish(uint8_t error, const uint8_t *data, size_t length, uint32_t now)
{
    ble_protocol_frame_t reply = {0};
    reply.kind = 1U; reply.command = request.command;
    reply.sequence = request.sequence; reply.session = request.session;
    reply.payload[0] = error;
    reply.length = (uint16_t)(1U + (error == OK ? length : 0U));
    if (error == OK && length != 0U) { memcpy(reply.payload + 1U, data, length); }
    if (ble_protocol_encode(&reply, cached, sizeof(cached), &cached_length) == WATCH_OK) {
        completed_ms = now;
        cache_present = true;
        enqueue(cached, cached_length);
    }
    phase = IDLE;
}

/* APP-06独立线上编码，不把内部枚举或C结构体直接发给手机。 */
static void health_payload(uint8_t data[32],uint32_t now)
{
    memset(data,0,32U);data[0]=1U;data[1]=data[2]=DATA_MISSING;
    data[5]=1U; /* bit0：O2是未标定估算。 */
    put32(data+12U,UINT32_MAX);put32(data+16U,UINT32_MAX);put32(data+20U,UINT32_MAX);
    put32(data+24U,now);
    max30102_state_t raw;health_quality_state_t quality;health_measurement_state_t value;
    memset(&raw,0,sizeof(raw));memset(&quality,0,sizeof(quality));memset(&value,0,sizeof(value));
    max30102_get_state(&raw);
    (void)health_quality_get_state(&quality);
    (void)health_measurement_get_state(&value);
    switch(quality.phase) {
    case HEALTH_QUALITY_NO_CONTACT:data[3]=1U;break;
    case HEALTH_QUALITY_WARMING:data[3]=2U;break;
    case HEALTH_QUALITY_SATURATED:data[3]=3U;break;
    case HEALTH_QUALITY_WEAK:data[3]=4U;break;
    case HEALTH_QUALITY_UNSTABLE:data[3]=5U;break;
    case HEALTH_QUALITY_READY:data[3]=6U;break;
    case HEALTH_QUALITY_BAD_DATA:data[3]=7U;break;
    default:data[3]=0U;break;
    }
    switch(value.phase) {
    case HEALTH_MEASURE_COLLECTING:data[4]=1U;break;
    case HEALTH_MEASURE_ANALYZING:data[4]=2U;break;
    case HEALTH_MEASURE_READY:data[4]=3U;break;
    case HEALTH_MEASURE_REJECTED:data[4]=4U;break;
    default:data[4]=0U;break;
    }
    if(raw.ready)data[5]|=2U;
    uint32_t age=raw.sample_count!=0U ? now-raw.sample.timestamp_ms : UINT32_MAX;
    if(raw.sample_count!=0U)put32(data+12U,age);
    bool invalid=raw.status==WATCH_IO_ERROR || raw.status==WATCH_INVALID_DATA || raw.status==WATCH_TIMEOUT;
    if(invalid) {
        data[1]=data[2]=DATA_INVALID;
        data[3]=raw.ambient_light_overflow ? 8U : raw.status==WATCH_TIMEOUT ? 10U :
                raw.status==WATCH_IO_ERROR ? 9U : 7U;
    } else if(raw.sample_count!=0U && age>=200U) {
        data[1]=data[2]=DATA_STALE;data[3]=11U;
    } else if(raw.ready && raw.sample.valid && raw.status==WATCH_OK) {
        data[5]|=4U;
        uint32_t result_age=now-value.result_timestamp_ms;
        if(value.analysis_available) {
            put32(data+16U,result_age);put32(data+20U,result_age);
            put32(data+28U,value.result_timestamp_ms);
        }
        if(quality.phase==HEALTH_QUALITY_READY && value.analysis_available && result_age<1000U) {
            if(value.result.heart_rate_valid && isfinite(value.result.bpm) &&
               value.result.bpm>=40.0f && value.result.bpm<=180.0f) {
                data[1]=DATA_VALID;put16(data+6U,(uint16_t)(value.result.bpm*10.0f+0.5f));
            }
            if(value.result.spo2_valid && isfinite(value.result.spo2_estimate) &&
               value.result.spo2_estimate>=70.0f && value.result.spo2_estimate<=100.0f) {
                data[2]=DATA_VALID;put16(data+8U,(uint16_t)(value.result.spo2_estimate*100.0f+0.5f));
            }
        }
    }
}

static void status_payload(uint8_t data[42], uint32_t now)
{
    /* 整帧固定快照，未支持/无效值字段先置零，未知age为FFFFFFFF。 */
    memset(data, 0, 42U);
    put32(data, now);
    put32(data + 15U, UINT32_MAX); put32(data + 22U, UINT32_MAX);
    put32(data + 31U, UINT32_MAX); put32(data + 38U, UINT32_MAX);
    uint32_t utc = 0U;
    watch_status_t result = time_service_get(&utc);
    data[4] = result == WATCH_OK && utc >= UTC_MIN && utc <= UTC_MAX ? DATA_VALID :
              result == WATCH_NOT_READY ? DATA_MISSING : DATA_INVALID;
    if (data[4] == DATA_VALID) { put32(data + 5U, utc); }

    mpu6050_state_t motion;
    pedometer_status_t steps;
    memset(&motion, 0, sizeof(motion)); memset(&steps, 0, sizeof(steps));
    mpu6050_get_state(&motion);
    result = pedometer_get_state(&steps);
    if (motion.sample_count != 0U) { put32(data + 15U, now - motion.sample.timestamp_ms); }
    if (result != WATCH_OK || (motion.status != WATCH_OK && motion.status != WATCH_NOT_READY)) {
        data[9] = DATA_INVALID;
    } else if (motion.sample_count != 0U && (uint32_t)(now - motion.sample.timestamp_ms) > 1000U) {
        data[9] = DATA_STALE;
    } else if (!motion.sample.valid || motion.sample_count == 0U ||
               (steps.state != PEDOMETER_READY && steps.state != PEDOMETER_VERIFYING)) {
        data[9] = DATA_MISSING;
    } else {
        data[9] = DATA_VALID; put32(data + 11U, steps.step_count);
    }
    battery_adc_state_t battery;
    memset(&battery, 0, sizeof(battery));
    result = battery_adc_get_state(&battery);
    if (battery.sample_count != 0U) { put32(data + 22U, now - battery.timestamp_ms); }
    if (result == WATCH_NOT_IMPLEMENTED) { data[19] = DATA_UNSUPPORTED; }
    else if (battery.sample_count != 0U && (uint32_t)(now - battery.timestamp_ms) >= 1000U) {
        data[19] = DATA_STALE;
    } else if (battery.valid && result == WATCH_OK) {
        data[19] = DATA_VALID; put16(data + 20U, battery.battery_mv);
    } else { data[19] = result == WATCH_NOT_READY ||
                       (battery.sample_count == 0U && result == WATCH_OK) ? DATA_MISSING : DATA_INVALID; }
    battery_service_state_t estimate;memset(&estimate,0,sizeof(estimate));
    result=battery_service_get_state(&estimate);
    data[26]=data[19];
    if(data[19]==DATA_VALID) {
        data[26]=result==WATCH_OK && estimate.battery.valid ? DATA_VALID : DATA_MISSING;
        if(data[26]==DATA_VALID)data[27]=estimate.battery.percent;
    }
    uint8_t health[32];health_payload(health,now);
    data[28]=health[1];data[35]=health[2];
    memcpy(data+29U,health+6U,2U);memcpy(data+31U,health+16U,4U);
    memcpy(data+36U,health+8U,2U);memcpy(data+38U,health+20U,4U);
}

/* 只报告已提交缓存或明确默认值；保存中不把候选值当成成功读回。 */
static uint8_t settings_snapshot(settings_state_t *store, settings_config_t *config)
{
    watch_status_t result = settings_get_state(store);
    if (result != WATCH_OK) return wire_error(result);
    if (store->busy) return BUSY;
    if (!store->ready) return NOT_READY;
    return wire_error(settings_config_load(config));
}

static void finish_settings(const settings_state_t *store, const settings_config_t *config, uint32_t now)
{
    uint8_t data[SETTINGS_REPLY_BYTES] = {0};
    data[0] = 1U; /* 线上配置结构版本；不是Flash载荷版本。 */
    data[1] = (uint8_t)((store->valid && store->length >= 16U ? 1U : 0U) |
                       (store->valid && store->length == 24U ? 2U : 0U));
    put32(data + 4U, store->generation);
    put16(data + 8U, (uint16_t)config->reminder_delay_seconds);
    put16(data + 10U, (uint16_t)config->activity_minutes);
    data[12] = config->activity_enabled ? 1U : 0U;
    put16(data + 14U, SETTINGS_REMINDER_MIN_SECONDS);
    put16(data + 16U, SETTINGS_REMINDER_MAX_SECONDS);
    put16(data + 18U, SETTINGS_REMINDER_STEP_SECONDS);
    put16(data + 20U, SETTINGS_ACTIVITY_MIN_MINUTES);
    put16(data + 22U, SETTINGS_ACTIVITY_MAX_MINUTES);
    put16(data + 24U, SETTINGS_ACTIVITY_STEP_MINUTES);
    finish(OK, data, sizeof(data), now);
}

static uint8_t history_state(record_store_state_t *store)
{
    watch_status_t status=record_store_get_state(store);
    if (status!=WATCH_OK) return wire_error(status);
    if (!store->ready) return NOT_READY;
    if (store->busy) return BUSY;
    if (store->readonly) return IO_ERROR;
    return OK;
}

static void finish_history(uint32_t next,uint32_t now)
{
    history_data[0]=1U;
    history_data[1]=history_filter;
    history_data[2]=history_count;
    history_data[3]=next==0U ? 1U : 0U;
    put32(history_data+4U,history_oldest);
    put32(history_data+8U,history_end);
    put32(history_data+12U,next);
    finish(OK,history_data,HISTORY_HEADER_BYTES+history_count*HISTORY_RECORD_BYTES,now);
}

/* 每轮至多读一条真实记录；类型不匹配也消耗扫描预算，空页可有后续游标。 */
static void history_step(uint32_t now)
{
    if ((uint32_t)(now-history_started_ms)>=HISTORY_TIMEOUT_MS) {
        finish(TIMEOUT,NULL,0U,now);return;
    }
    record_store_state_t store;
    uint8_t error=history_state(&store);
    if (error==BUSY || error==NOT_READY) {
        return;
    }
    if (error!=OK) {finish(error,NULL,0U,now);return;}
    if (store.oldest_id!=history_oldest || store.newest_id<history_end) {
        finish(CURSOR_EXPIRED,NULL,0U,now);return;
    }
    uint32_t id=0U;
    watch_status_t status=record_store_find_next(history_cursor,history_end,&id);
    if (status==WATCH_NOT_READY) return;
    if (status!=WATCH_OK) {finish(wire_error(status),NULL,0U,now);return;}
    if (id==0U) {finish_history(0U,now);return;}
    record_t record;
    status=record_store_read(id,&record);
    if (status==WATCH_NOT_READY) return;
    if (status!=WATCH_OK) {finish(wire_error(status),NULL,0U,now);return;}
    /* 类型2只有明确日界的时间才有日汇总含义，坏载荷不能默默导出。 */
    if (record.type==RECORD_STORE_TYPE_DAILY_STEPS &&
        (record.utc_seconds<UTC_MIN || record.utc_seconds>UTC_MAX ||
         (record.utc_seconds!=UTC_MIN && (record.utc_seconds+28800U)%86400U!=0U))) {
        finish(IO_ERROR,NULL,0U,now);return;
    }
    ++history_scanned;
    if (history_filter==0U || record.type==history_filter) {
        uint8_t *entry=history_data+HISTORY_HEADER_BYTES+history_count*HISTORY_RECORD_BYTES;
        put32(entry,id);put32(entry+4U,record.utc_seconds);put32(entry+8U,record.value);
        put16(entry+12U,record.type);entry[14]=record.utc_seconds==0U ? 0U : 1U;
        ++history_count;
    }
    if (id==history_end) {finish_history(0U,now);return;}
    history_cursor=id+1U;
    if (history_count==history_limit || history_scanned==HISTORY_SCAN_LIMIT) {
        uint32_t next=0U;
        status=record_store_find_next(history_cursor,history_end,&next);
        if (status!=WATCH_OK) {finish(wire_error(status),NULL,0U,now);return;}
        finish_history(next,now);
    }
}

static void begin_history(uint32_t now)
{
    if (request.length!=16U) {finish(BAD_LENGTH,NULL,0U,now);return;}
    const uint8_t *p=request.payload;
    uint32_t cursor=get32(p+4U),end=get32(p+8U),oldest=get32(p+12U);
    bool first=cursor==0U && end==0U && oldest==0U;
    if (p[0]!=1U || p[1]>2U || p[2]==0U || p[2]>HISTORY_PAGE_LIMIT || p[3]!=0U ||
        (!first && (oldest==0U || cursor<oldest || cursor>end || end==UINT32_MAX))) {
        finish(BAD_VALUE,NULL,0U,now);return;
    }
    record_store_state_t store;
    uint8_t error=history_state(&store);
    if (error!=OK) {finish(error,NULL,0U,now);return;}
    if (!first && (oldest!=store.oldest_id || end>store.newest_id)) {
        finish(CURSOR_EXPIRED,NULL,0U,now);return;
    }
    memset(history_data,0,sizeof(history_data));
    history_filter=p[1];history_limit=p[2];history_count=history_scanned=0U;
    history_oldest=first ? store.oldest_id : oldest;
    history_end=first ? store.newest_id : end;
    history_cursor=first ? store.oldest_id : cursor;
    history_started_ms=now;
    if (history_end==0U) {finish_history(0U,now);return;}
    phase=HISTORY_READBACK;
}

static void encode_event(uint8_t *p,const safety_event_t *event)
{
    put32(p,event->event_id);put32(p+4U,event->revision);put32(p+8U,event->utc_seconds);
    put32(p+12U,event->started_ms);put32(p+16U,event->updated_ms);
    p[20]=event->source;p[21]=event->phase;p[22]=event->flags;p[23]=0U;
}

static void finish_events(uint32_t now)
{
    if(request.length!=12U) {finish(BAD_LENGTH,NULL,0U,now);return;}
    const uint8_t *p=request.payload;
    if(p[0]!=1U || p[1]==0U || p[1]>SAFETY_PAGE_LIMIT || p[2]!=0U || p[3]!=0U) {
        finish(BAD_VALUE,NULL,0U,now);return;
    }
    safety_state_t state;(void)safety_get_state(&state);
    if(!state.epoch_ready) {finish(NOT_READY,NULL,0U,now);return;}
    if(get32(p+4U)!=0U && get32(p+4U)!=state.boot_epoch) {finish(EPOCH_CHANGED,NULL,0U,now);return;}
    safety_event_t page[SAFETY_PAGE_LIMIT];unsigned count=0U;uint32_t oldest=0U,newest=0U,next=0U;
    watch_status_t result=safety_read_events(get32(p+8U),p[1],page,&count,&oldest,&newest,&next);
    if(result!=WATCH_OK) {finish(wire_error(result),NULL,0U,now);return;}
    if(get32(p+8U)!=0U && oldest!=0U && get32(p+8U)<oldest) {finish(EVENT_GONE,NULL,0U,now);return;}
    uint8_t data[28U+24U*SAFETY_PAGE_LIMIT]={0};
    data[0]=1U;data[1]=(uint8_t)count;data[2]=next==0U ? 1U : 0U;
    put32(data+4U,state.boot_epoch);put32(data+8U,oldest);put32(data+12U,newest);
    put32(data+16U,next);put32(data+24U,now);
    for(unsigned i=0U;i<count;++i)encode_event(data+28U+24U*i,&page[i]);
    finish(OK,data,28U+24U*count,now);
}

static void finish_event_action(uint32_t now,bool cancel)
{
    if(request.length!=16U) {finish(BAD_LENGTH,NULL,0U,now);return;}
    const uint8_t *p=request.payload;
    if(p[0]!=1U || p[1]!=(cancel ? 1U : 0U) || p[2]!=0U || p[3]!=0U ||
       get32(p+4U)==0U || get32(p+8U)==0U || get32(p+12U)==0U) {
        finish(BAD_VALUE,NULL,0U,now);return;
    }
    safety_action_result_t action=cancel ? safety_cancel_event(get32(p+4U),get32(p+8U),get32(p+12U)) :
        safety_ack(get32(p+4U),get32(p+8U),get32(p+12U));
    uint8_t error=action==SAFETY_ACTION_NOT_READY ? NOT_READY : action==SAFETY_ACTION_EPOCH_CHANGED ? EPOCH_CHANGED :
        action==SAFETY_ACTION_CONFLICT ? EVENT_CONFLICT : action==SAFETY_ACTION_GONE ? EVENT_GONE : OK;
    if(error!=OK) {finish(error,NULL,0U,now);return;}
    safety_event_t event[SAFETY_PAGE_LIMIT];unsigned count;uint32_t oldest,newest,next;
    watch_status_t result=safety_read_events(get32(p+8U),1U,event,&count,&oldest,&newest,&next);
    if(result!=WATCH_OK || count!=1U || event[0].event_id!=get32(p+8U)) {finish(INTERNAL,NULL,0U,now);return;}
    uint8_t data[20]={0};data[0]=1U;data[1]=event[0].phase;data[2]=event[0].flags;
    put32(data+4U,get32(p+4U));put32(data+8U,event[0].event_id);put32(data+12U,event[0].revision);
    put32(data+16U,event[0].updated_ms);finish(OK,data,sizeof(data),now);
}

static void finish_services(uint32_t now)
{
    if(request.length!=0U) {finish(BAD_LENGTH,NULL,0U,now);return;}
    uint8_t data[32]={0};data[0]=1U;put16(data+2U,1U);put16(data+6U,BLE_PROTOCOL_MAX_PAYLOAD);
    put32(data+8U,0xFFU); /* 设置/历史/健康/事件/ACK/取消/OTA查询/电量估算。 */
    safety_state_t state;(void)safety_get_state(&state);
    if(state.epoch_ready) {put32(data+12U,state.boot_epoch);put16(data+16U,1U);}
    data[18]=SAFETY_EVENT_CAPACITY;data[19]=HISTORY_PAGE_LIMIT;
    put16(data+20U,200U);put16(data+22U,500U);put32(data+24U,WATCH_BOOT_BASE);
    finish(OK,data,sizeof(data),now);
}

static void finish_ota(uint32_t now)
{
    const uint8_t *p=request.payload;
    if(request.command==CMD_OTA_QUERY) {
        if(request.length!=0U) {finish(BAD_LENGTH,NULL,0U,now);return;}
        uint8_t data[OTA_QUERY_BYTES];ota_query_payload(data);finish(OK,data,sizeof(data),now);return;
    }
    if(request.command==CMD_OTA_BEGIN) {
        if(request.length!=OTA_MANIFEST_BYTES) {finish(BAD_LENGTH,NULL,0U,now);return;}
        ota_manifest_t manifest;
        if(ota_parse_manifest(p,request.length,&manifest)!=WATCH_OK) {finish(BAD_VALUE,NULL,0U,now);return;}
    } else if(request.command==CMD_OTA_CHUNK) {
        if(request.length<12U || get16(p+2U)==0U || get16(p+2U)>OTA_CHUNK_BYTES ||
           request.length!=12U+get16(p+2U)) {finish(BAD_LENGTH,NULL,0U,now);return;}
        uint32_t offset=get32(p+8U);
        if(p[0]!=1U || p[1]!=0U || offset>=WATCH_APP_SIZE || get16(p+2U)>WATCH_APP_SIZE-offset ||
           offset%4U!=0U || get16(p+2U)%4U!=0U) {finish(BAD_VALUE,NULL,0U,now);return;}
    } else {
        if(request.length!=8U) {finish(BAD_LENGTH,NULL,0U,now);return;}
        if(p[0]!=1U || p[1]>(request.command==CMD_OTA_FINISH ? 1U : 0U) || p[2]!=0U || p[3]!=0U) {
            finish(BAD_VALUE,NULL,0U,now);return;
        }
    }
    /* 传输和安装能力未启用时只报不支持；不读取或改写任何Flash分区。 */
    finish(UNSUPPORTED,NULL,0U,now);
}

static void execute(uint32_t now)
{
    if (phase==HISTORY_READBACK) {history_step(now);return;}
    if (phase == SETTINGS_READBACK) {
        settings_state_t store;
        settings_config_t config;
        uint8_t error = settings_snapshot(&store, &config);
        if (error == BUSY || error == NOT_READY) {
            /* 超时只结束协议等待，不取消可能已经开始的Flash事务。 */
            if ((uint32_t)(now - settings_started_ms) >= SETTINGS_TIMEOUT_MS)
                finish(TIMEOUT, NULL, 0U, now);
            return;
        }
        if (error == OK && store.last_save_status != WATCH_OK)
            error = wire_error(store.last_save_status);
        if (error == OK && (!store.valid || store.length != 24U ||
            store.generation != settings_expected_generation ||
            config.reminder_delay_seconds != settings_candidate.reminder_delay_seconds ||
            config.activity_minutes != settings_candidate.activity_minutes ||
            config.activity_enabled != settings_candidate.activity_enabled ||
            config.diagnostic_counter != settings_candidate.diagnostic_counter)) error = IO_ERROR;
        if (error == OK) finish_settings(&store, &config, now);
        else finish(error, NULL, 0U, now);
        return;
    }
    if (phase == READBACK) {
        if ((uint32_t)(now - written_ms) < 5U) { return; }
        uint32_t actual = 0U;
        watch_status_t result = time_service_get(&actual);
        if (result == WATCH_OK && (actual < target_utc || actual > UTC_MAX ||
                                  (uint64_t)actual > (uint64_t)target_utc + 1U)) {
            result = WATCH_IO_ERROR;
        }
        uint8_t bytes[4]; put32(bytes, actual);
        finish(wire_error(result), bytes, sizeof(bytes), now);
        return;
    }
    if (phase != EXECUTE) { return; }
    if (request.command == CMD_INFO) {
        if (request.length != 0U) { finish(BAD_LENGTH, NULL, 0U, now); return; }
        uint8_t data[52] = {0};
        memcpy(data, uid_bytes, sizeof(uid_bytes));
        put16(data + 12U, 1U);  /* 项目核心板加模块；硬件修订号仍为未知0 */
        /* 现有App只接受bit0..8；新扩展统一由GetServices查询，不占用保留位。 */
        put32(data + 16U, 0x1DFU); /* SESSION、电压、估算电量、HR/O2；不声明日步数。 */
        data[20] = firmware_length;
        memcpy(data + 21U, firmware_version, firmware_length);
        finish(OK, data, 21U + firmware_length, now);
    } else if (request.command == CMD_STATUS) {
        if (request.length != 0U) { finish(BAD_LENGTH, NULL, 0U, now); return; }
        uint8_t data[42]; status_payload(data, now);
        finish(OK, data, sizeof(data), now);
    } else if (request.command == CMD_HEALTH) {
        if(request.length!=0U) {finish(BAD_LENGTH,NULL,0U,now);return;}
        uint8_t data[32];health_payload(data,now);finish(OK,data,sizeof(data),now);
    } else if(request.command==CMD_EVENTS) {
        finish_events(now);
    } else if(request.command==CMD_ACK || request.command==CMD_EVENT_CANCEL) {
        finish_event_action(now,request.command==CMD_EVENT_CANCEL);
    } else if(request.command==CMD_SERVICES) {
        finish_services(now);
    } else if(request.command>=CMD_OTA_QUERY && request.command<=CMD_OTA_ABORT) {
        finish_ota(now);
    } else if (request.command == CMD_GET_SETTINGS) {
        if (request.length != 0U) { finish(BAD_LENGTH, NULL, 0U, now); return; }
        settings_state_t store;
        settings_config_t config;
        uint8_t error = settings_snapshot(&store, &config);
        if (error == OK) finish_settings(&store, &config, now);
        else finish(error, NULL, 0U, now);
    } else if (request.command == CMD_SET_SETTINGS) {
        if (request.length != 12U) { finish(BAD_LENGTH, NULL, 0U, now); return; }
        const uint8_t *p = request.payload;
        uint32_t delay = get16(p + 2U), minutes = get16(p + 4U);
        if (p[0] != 1U || p[1] != 0U || p[6] > 1U || p[7] != 0U ||
            delay < SETTINGS_REMINDER_MIN_SECONDS || delay > SETTINGS_REMINDER_MAX_SECONDS ||
            delay % SETTINGS_REMINDER_STEP_SECONDS != 0U ||
            minutes < SETTINGS_ACTIVITY_MIN_MINUTES || minutes > SETTINGS_ACTIVITY_MAX_MINUTES ||
            minutes % SETTINGS_ACTIVITY_STEP_MINUTES != 0U) {
            finish(BAD_VALUE, NULL, 0U, now); return;
        }
        settings_state_t store;
        uint8_t error = settings_snapshot(&store, &settings_candidate);
        if (error != OK) { finish(error, NULL, 0U, now); return; }
        if (get32(p + 8U) != store.generation) {
            finish(CONFIG_CONFLICT, NULL, 0U, now); return;
        }
        watch_status_t result = settings_config_save_reminders(delay, minutes, p[6] != 0U);
        if (result != WATCH_OK) { finish(wire_error(result), NULL, 0U, now); return; }
        settings_candidate.reminder_delay_seconds = delay;
        settings_candidate.activity_minutes = minutes;
        settings_candidate.activity_enabled = p[6] != 0U;
        settings_expected_generation = store.valid ? store.generation + 1U : 1U;
        settings_started_ms = now;
        phase = SETTINGS_READBACK;
    } else if (request.command == CMD_HISTORY) {
        begin_history(now);
    } else if (request.command == CMD_TIME) {
        if (request.length != 4U) { finish(BAD_LENGTH, NULL, 0U, now); return; }
        target_utc = get32(request.payload);
        if (target_utc < UTC_MIN || target_utc > UTC_MAX) {
            finish(BAD_VALUE, NULL, 0U, now); return;
        }
        watch_status_t result = time_service_set(target_utc);
        /* 统计调用次数而非宣称RTC成功；失败也缓存，防止不确定写后重复执行。 */
        increment(&state.rtc_writes);
        if (result != WATCH_OK) { finish(wire_error(result), NULL, 0U, now); }
        else { written_ms = board_millis(); phase = READBACK; }
    } else { finish(UNSUPPORTED, NULL, 0U, now); }
}

watch_status_t phone_sync_init(const char *firmware, const uint32_t uid[3])
{
    initialized = false;
#if WATCH_F06_STATUS_SILENCE_TEST
    status_silence_test = false; request_silenced = false; status_silence_deadline = 0U;
#endif
    if (firmware == NULL || uid == NULL) { return WATCH_INVALID_ARGUMENT; }
    size_t length = 0U;
    while (length < 32U && firmware[length] != '\0') {
        if ((unsigned char)firmware[length] < 32U || (unsigned char)firmware[length] > 126U) {
            return WATCH_INVALID_ARGUMENT;
        }
        ++length;
    }
    if (length == 0U || length > 31U) { return WATCH_INVALID_ARGUMENT; }
    memset(&state, 0, sizeof(state)); memset(&request, 0, sizeof(request));
    tx_head = tx_count = 0U; phase = IDLE; cache_present = false; tx_started = false;
    cached_length = 0U; firmware_length = (uint8_t)length;
    memcpy(firmware_version, firmware, length); firmware_version[length] = '\0';
    for (unsigned i = 0U; i < 3U; ++i) { put32(uid_bytes + i * 4U, uid[i]); }
    uart_errors = uart_port_get_error_count();
    ble_protocol_init(receive_frame, NULL);
    initialized = true;
    return WATCH_OK;
}

watch_status_t phone_sync_get_state(phone_sync_state_t *out)
{
    if (out == NULL) { return WATCH_INVALID_ARGUMENT; }
    *out = state; out->executing = phase != IDLE;
    return initialized ? WATCH_OK : WATCH_NOT_READY;
}

watch_status_t phone_sync_process(void)
{
    if (!initialized) { return WATCH_NOT_READY; }
    uint32_t now = board_millis();
#if WATCH_F06_STATUS_SILENCE_TEST
    if (status_silence_test && (int32_t)(now - status_silence_deadline) >= 0) {
        status_silence_test = false;
    }
#endif
    /* 周期失效后不再恢复，避免32位时基绕回时复活很久以前的应答。 */
    if (cache_present && (uint32_t)(now - completed_ms) > 30000U) { cache_present = false; }
    uint8_t bytes[16]; size_t received = 0U;
    watch_status_t result = ble_link_receive(bytes, sizeof(bytes), &received);
    uint32_t errors = uart_port_get_error_count();
    if (result != WATCH_OK || errors != uart_errors) {
        ble_protocol_reset(); increment(&state.uart_resets);
    } else { (void)ble_protocol_feed(bytes, received, now); }
    uart_errors = errors;
    ble_protocol_expire(now);
    execute(now);
    if (tx_count != 0U && (!tx_started || (uint32_t)(now - last_tx_ms) >= 5U)) {
        tx_frame_t *slot = &tx[tx_head];
        size_t length = slot->length - slot->offset;
        if (length > 16U) { length = 16U; }
        watch_status_t sent = ble_link_send(slot->bytes + slot->offset, length);
        tx_started = true; last_tx_ms = now;
        if (sent == WATCH_OK) { slot->offset += length; }
        else { increment(&state.tx_errors); result = sent; }
        /* 半帧失败结束该次发送；完整缓存保留，等待手机重传请求。 */
        if (sent != WATCH_OK || slot->offset == slot->length) {
            tx_head = (tx_head + 1U) % TX_SLOTS; --tx_count;
        }
    }
    return result;
}

#if WATCH_F06_STATUS_SILENCE_TEST
void phone_sync_toggle_status_silence_test(void)
{
    status_silence_test = !status_silence_test;
    status_silence_deadline = status_silence_test ? board_millis() + 120000U : 0U;
}

bool phone_sync_status_silence_test_enabled(void)
{
    return status_silence_test;
}
#endif
