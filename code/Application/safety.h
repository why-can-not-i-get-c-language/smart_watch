#ifndef WATCH_SAFETY_H
#define WATCH_SAFETY_H
#include "watch_types.h"
typedef enum { SAFETY_IDLE=0, SAFETY_COUNTDOWN, SAFETY_REQUESTED,
    SAFETY_CANCELLED, SAFETY_ERROR } safety_phase_t;
/* 事件身份由UID、持久化boot_epoch和event_id组成；ACK仅确认指定修订已收到。 */
#define SAFETY_EVENT_CAPACITY 8U
#define SAFETY_PAGE_LIMIT 3U
typedef struct {
    uint32_t event_id,revision,utc_seconds,started_ms,updated_ms;
    uint8_t source,phase,flags;
} safety_event_t;
typedef enum { SAFETY_ACTION_OK=0,SAFETY_ACTION_NOT_READY,SAFETY_ACTION_EPOCH_CHANGED,
    SAFETY_ACTION_CONFLICT,SAFETY_ACTION_GONE } safety_action_result_t;
typedef struct {
    safety_phase_t phase;
    watch_status_t status;
    uint32_t event_id, started_ms, requested_ms, countdown_remaining_ms;
    uint32_t notification_count;
    bool active, needs_phone, phone_received;
    uint32_t boot_epoch,revision;
    bool epoch_ready;
} safety_state_t;
void safety_init(void);
watch_status_t safety_process(uint32_t now_ms);
watch_status_t safety_get_state(safety_state_t *state);
const char *safety_label(safety_phase_t phase);
/* 在现有唤醒过滤后调用。仅SOS详情页允许新发起；活动后KEY/SOS全局取消。
 * 返回未消费事件，启动/取消同帧的其他按键也消费，抑制到释放的完整手势。
 * 调用者可在熄屏时先唤醒并消费首次手势，状态机不会因此自动确认或重发。 */
uint32_t safety_filter_buttons(uint32_t events, uint32_t now_ms, bool allow_start);
/* 保留原入口；只供已确认允许新发起的详情上下文调用。 */
watch_status_t safety_handle_buttons(uint32_t events, uint32_t now_ms);
/* 跌倒逻辑属于F17，仍明确未实现。 */
watch_status_t safety_update_motion(const motion_sample_t *sample);
watch_status_t safety_cancel(void);
/* 只读分页；每轮从0重查有限队列可获取同一事件的新修订。 */
watch_status_t safety_read_events(uint32_t cursor,unsigned limit,safety_event_t *events,
    unsigned *count,uint32_t *oldest,uint32_t *newest,uint32_t *next);
safety_action_result_t safety_ack(uint32_t epoch,uint32_t event_id,uint32_t revision);
safety_action_result_t safety_cancel_event(uint32_t epoch,uint32_t event_id,uint32_t revision);
#endif
