#include "safety.h"
#include "buttons.h"
#include <limits.h>
#include <string.h>

enum { COUNTDOWN_MS=5000U };
static safety_state_t current;
static uint8_t blocked;
static bool initialized;

static void increment(uint32_t *value)
{
    if (*value!=UINT32_MAX) ++*value;
}

void safety_init(void)
{
    memset(&current,0,sizeof(current));
    current.phase=SAFETY_IDLE;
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
    if (current.phase==SAFETY_COUNTDOWN) {
        uint32_t elapsed=now_ms-current.started_ms;
        current.countdown_remaining_ms=elapsed<COUNTDOWN_MS ? COUNTDOWN_MS-elapsed : 0U;
        if (elapsed>=COUNTDOWN_MS) {
            current.phase=SAFETY_REQUESTED;
            current.requested_ms=now_ms;
            current.needs_phone=true;
            increment(&current.notification_count);
        }
    }
    return current.status;
}

watch_status_t safety_cancel(void)
{
    if (!initialized) return WATCH_NOT_READY;
    if (current.active) {
        current.phase=SAFETY_CANCELLED;
        current.active=current.needs_phone=false;
        current.countdown_remaining_ms=0U;
        increment(&current.notification_count);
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
        if (current.event_id==UINT32_MAX) {
            current.phase=SAFETY_ERROR;current.status=WATCH_INVALID_DATA;
        } else {
            ++current.event_id;
            current.phase=SAFETY_COUNTDOWN;current.status=WATCH_OK;
            current.started_ms=now_ms;current.requested_ms=0U;
            current.countdown_remaining_ms=COUNTDOWN_MS;
            current.active=true;current.needs_phone=current.phone_received=false;
            increment(&current.notification_count);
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
    static const char *const labels[]={"OFF","SOS COUNTDOWN","WAIT PHONE","CANCELLED","ID LIMIT"};
    return (unsigned)phase<sizeof(labels)/sizeof(labels[0]) ? labels[phase] : "STATE ERROR";
}
