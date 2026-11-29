#include "safety.h"
#include "buttons.h"
#include "board_port.h"
#include "record_store.h"
#include "time_service.h"
#include <limits.h>
#include <string.h>

enum { COUNTDOWN_MS=5000U };
static safety_state_t current;
static uint8_t blocked;
static bool initialized;
static safety_event_t event_queue[SAFETY_EVENT_CAPACITY];
static unsigned event_head,event_count;
static uint8_t epoch_phase;
static uint32_t pending_epoch;
static void increment(uint32_t *value);

/* 使用现有事务历史的提交ID，避免RTC重置或手机会话号导致跨开机身份复用。
 * 只提交代号；事件队列留RAM，重启后的补报能力明确为不支持。 */
static void epoch_process(void)
{
    if(epoch_phase>=2U)return;
    record_store_state_t store;
    if(record_store_get_state(&store)!=WATCH_OK || !store.ready || store.busy)return;
    if(store.readonly) {epoch_phase=3U;return;}
    if(epoch_phase==0U) {
        if(store.newest_id>=UINT32_MAX-1U) {epoch_phase=3U;return;}
        record_t record={0U,1U,RECORD_STORE_TYPE_BOOT_EPOCH};
        (void)time_service_get(&record.utc_seconds);
        pending_epoch=store.newest_id+1U;
        if(record_store_append(&record)==WATCH_OK)epoch_phase=1U;
    } else {
        record_t record;
        watch_status_t status=record_store_read(pending_epoch,&record);
        if(status==WATCH_NOT_READY)return;
        if(status==WATCH_OK && record.type==RECORD_STORE_TYPE_BOOT_EPOCH && record.value==1U) {
            current.boot_epoch=pending_epoch;current.epoch_ready=true;epoch_phase=2U;
        } else epoch_phase=3U;
    }
}

static safety_event_t *find_event(uint32_t id)
{
    for(unsigned i=0U;i<event_count;++i) {
        safety_event_t *e=&event_queue[(event_head+i)%SAFETY_EVENT_CAPACITY];
        if(e->event_id==id)return e;
    }
    return NULL;
}

static void change_phase(safety_phase_t phase,uint32_t now_ms)
{
    current.phase=phase;++current.revision;current.phone_received=false;
    current.active=phase==SAFETY_COUNTDOWN || phase==SAFETY_REQUESTED;
    current.needs_phone=phase==SAFETY_REQUESTED;
    safety_event_t *event=find_event(current.event_id);
    if(event!=NULL) {
        event->revision=current.revision;event->updated_ms=now_ms;
        event->phase=phase==SAFETY_COUNTDOWN ? 1U : phase==SAFETY_REQUESTED ? 2U : 3U;
        event->flags=(uint8_t)((event->flags&1U) | (current.active ? 4U : 0U) |
                             (current.needs_phone ? 8U : 0U));
    }
    increment(&current.notification_count);
}

static void increment(uint32_t *value)
{
    if (*value!=UINT32_MAX) ++*value;
}

void safety_init(void)
{
    memset(&current,0,sizeof(current));
    current.phase=SAFETY_IDLE;
    memset(event_queue,0,sizeof(event_queue));event_head=event_count=0U;epoch_phase=0U;pending_epoch=0U;
    blocked=0U;initialized=true;
}

static void consume_gesture(uint32_t events)
{
    for (unsigned i=0U;i<3U;++i) {
        uint32_t key=(events>>(i*4U))&15U;
        if ((key&9U)!=0U && (key&2U)==0U) blocked|=(uint8_t)(1U<<i);
    }
}

watch_status_t safety_process(uint32_t now_ms)
{
    if (!initialized) return WATCH_NOT_READY;
    epoch_process();
    if (current.phase==SAFETY_COUNTDOWN) {
        uint32_t elapsed=now_ms-current.started_ms;
        current.countdown_remaining_ms=elapsed<COUNTDOWN_MS ? COUNTDOWN_MS-elapsed : 0U;
        if (elapsed>=COUNTDOWN_MS) {
            current.requested_ms=now_ms;
            change_phase(SAFETY_REQUESTED,now_ms);
        }
    }
    return current.status;
}

watch_status_t safety_cancel(void)
{
    if (!initialized) return WATCH_NOT_READY;
    if (current.active) {
        change_phase(SAFETY_CANCELLED,board_millis());
        current.countdown_remaining_ms=0U;
    }
    return current.status;
}

uint32_t safety_filter_buttons(uint32_t events,uint32_t now_ms,bool allow_start)
{
    if (!initialized) return events;
    uint32_t visible=events;
    for (unsigned i=0U;i<3U;++i) {
        if ((blocked&(1U<<i))!=0U) visible&=~(15UL<<(i*4U));
        if ((events&(BUTTON_BOARD_RELEASE<<(i*4U)))!=0U) blocked&=(uint8_t)~(1U<<i);
    }
    /* 先处理取消，再推进截止时刻；临界点取消不会先生成本地请求阶段。 */
    if (current.active && (visible&(BUTTON_BOARD_PRESS|BUTTON_BOARD_SHORT|BUTTON_BOARD_LONG|
        BUTTON_SOS_PRESS|BUTTON_SOS_SHORT|BUTTON_SOS_LONG))!=0U) {
        (void)safety_cancel();consume_gesture(events);return 0U;
    }
    if (allow_start && !current.active && (visible&BUTTON_SOS_LONG)!=0U) {
        if(event_count==SAFETY_EVENT_CAPACITY) {
            const safety_event_t *old=&event_queue[event_head];
            if(old->phase==3U && (old->flags&2U)!=0U) {
                event_head=(event_head+1U)%SAFETY_EVENT_CAPACITY;--event_count;
            }
        }
        if(event_count==SAFETY_EVENT_CAPACITY) {
            current.phase=SAFETY_ERROR;current.status=WATCH_NOT_READY;
        } else if (current.event_id==UINT32_MAX) {
            current.phase=SAFETY_ERROR;current.status=WATCH_INVALID_DATA;
        } else {
            ++current.event_id;
            current.status=WATCH_OK;current.revision=0U;
            current.started_ms=now_ms;current.requested_ms=0U;
            current.countdown_remaining_ms=COUNTDOWN_MS;
            safety_event_t *event=&event_queue[(event_head+event_count)%SAFETY_EVENT_CAPACITY];
            memset(event,0,sizeof(*event));++event_count;
            event->event_id=current.event_id;event->source=1U;event->started_ms=now_ms;
            if(time_service_get(&event->utc_seconds)==WATCH_OK)event->flags=1U;
            change_phase(SAFETY_COUNTDOWN,now_ms);
        }
        consume_gesture(events);return 0U;
    }
    (void)safety_process(now_ms);
    return visible;
}

watch_status_t safety_handle_buttons(uint32_t events, uint32_t now_ms)
{
    if (!initialized) return WATCH_NOT_READY;
    (void)safety_filter_buttons(events,now_ms,true);
    return current.status;
}

watch_status_t safety_update_motion(const motion_sample_t *sample)
{
    if(sample==NULL) return WATCH_INVALID_ARGUMENT;
    if(!sample->valid) return WATCH_NOT_READY;
    return WATCH_NOT_IMPLEMENTED;
}

watch_status_t safety_get_state(safety_state_t *state)
{
    if (state==NULL) return WATCH_INVALID_ARGUMENT;
    *state=current;
    return initialized ? WATCH_OK : WATCH_NOT_READY;
}

const char *safety_label(safety_phase_t phase)
{
    static const char *const labels[]={"OFF","SOS COUNTDOWN","WAIT PHONE","CANCELLED","EVENT LIMIT"};
    return (unsigned)phase<sizeof(labels)/sizeof(labels[0]) ? labels[phase] : "STATE ERROR";
}

watch_status_t safety_read_events(uint32_t cursor,unsigned limit,safety_event_t *out,
    unsigned *count,uint32_t *oldest,uint32_t *newest,uint32_t *next)
{
    if(out==NULL || count==NULL || oldest==NULL || newest==NULL || next==NULL ||
       limit==0U || limit>SAFETY_PAGE_LIMIT)return WATCH_INVALID_ARGUMENT;
    *count=0U;*oldest=*newest=*next=0U;
    if(!initialized || !current.epoch_ready)return WATCH_NOT_READY;
    if(event_count==0U)return WATCH_OK;
    *oldest=event_queue[event_head].event_id;
    *newest=event_queue[(event_head+event_count-1U)%SAFETY_EVENT_CAPACITY].event_id;
    for(unsigned i=0U;i<event_count;++i) {
        const safety_event_t *event=&event_queue[(event_head+i)%SAFETY_EVENT_CAPACITY];
        if(cursor!=0U && event->event_id<cursor)continue;
        if(*count==limit) {*next=event->event_id;break;}
        out[(*count)++]=*event;
    }
    return WATCH_OK;
}

static safety_action_result_t check_event(uint32_t epoch,uint32_t id,uint32_t revision,safety_event_t **event)
{
    if(!initialized || !current.epoch_ready)return SAFETY_ACTION_NOT_READY;
    if(epoch!=current.boot_epoch)return SAFETY_ACTION_EPOCH_CHANGED;
    *event=find_event(id);
    if(*event==NULL)return SAFETY_ACTION_GONE;
    if(revision!=(*event)->revision)return SAFETY_ACTION_CONFLICT;
    return SAFETY_ACTION_OK;
}

safety_action_result_t safety_ack(uint32_t epoch,uint32_t id,uint32_t revision)
{
    safety_event_t *event=NULL;
    safety_action_result_t result=check_event(epoch,id,revision,&event);
    if(result!=SAFETY_ACTION_OK)return result;
    event->flags=(uint8_t)((event->flags|2U)&~8U);
    if(id==current.event_id) {current.phone_received=true;current.needs_phone=false;}
    return SAFETY_ACTION_OK;
}

safety_action_result_t safety_cancel_event(uint32_t epoch,uint32_t id,uint32_t revision)
{
    safety_event_t *event=NULL;
    safety_action_result_t result=check_event(epoch,id,revision,&event);
    if(result!=SAFETY_ACTION_OK)return result;
    if(event->phase==3U)return SAFETY_ACTION_OK;
    if(id!=current.event_id || !current.active)return SAFETY_ACTION_CONFLICT;
    (void)safety_cancel();return SAFETY_ACTION_OK;
}
