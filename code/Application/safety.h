#ifndef WATCH_SAFETY_H
#define WATCH_SAFETY_H
#include "watch_types.h"
typedef enum { SAFETY_IDLE=0, SAFETY_COUNTDOWN, SAFETY_REQUESTED,
    SAFETY_CANCELLED, SAFETY_ERROR } safety_phase_t;
/* 这里只描述本地操作，未实现的手机协议不产生“已接收/已送达”状态。
 * event_id仅在本次开机递增，不能用于跨重启去重或送达证明。 */
typedef struct {
    safety_phase_t phase;
    watch_status_t status;
    uint32_t event_id, started_ms, requested_ms, countdown_remaining_ms;
    uint32_t notification_count;
    bool active, needs_phone, phone_received;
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
#endif
