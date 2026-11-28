#ifndef WATCH_HEALTH_H
#define WATCH_HEALTH_H
#include "watch_types.h"
typedef enum {
    HEALTH_QUALITY_NO_SAMPLE = 0,
    HEALTH_QUALITY_NO_CONTACT,
    HEALTH_QUALITY_WARMING,
    HEALTH_QUALITY_SATURATED,
    HEALTH_QUALITY_WEAK,
    HEALTH_QUALITY_UNSTABLE,
    HEALTH_QUALITY_READY,
    HEALTH_QUALITY_BAD_DATA
} health_quality_phase_t;

/* 质量仅供后续算法选择窗口，不是已确认佩戴、心率或血氧有效性。 */
typedef struct {
    health_quality_phase_t phase;
    watch_status_t status;
    uint32_t timestamp_ms, processed_samples, completed_windows;
    uint32_t red_dc, infrared_dc, red_ac_ppm, infrared_ac_ppm;
    uint16_t window_samples;
    bool fresh, contact_candidate, ready_for_processing;
} health_quality_state_t;

void health_quality_init(void);
/* 每次成功max30102_read后只调用一次；同批最多4样本允许同一主控读取时间戳。
 * now_ms与sample.timestamp_ms同源；不反推传感器转换时刻。 */
watch_status_t health_quality_update(const ppg_sample_t *sample, uint32_t now_ms);
/* 每5ms调用，sensor_available须来自真实驱动状态；无新样本不重复喂旧值。 */
watch_status_t health_quality_process(uint32_t now_ms, bool sensor_available);
/* 读取也检查200ms过期；ASCII标签可直接放入现有PPG详情。 */
watch_status_t health_quality_get_state(health_quality_state_t *state);
const char *health_quality_label(health_quality_phase_t phase);

/* F13-P03/F14尚未实现，输出心率/血氧明确无效，不把质量READY当成测量值。 */
watch_status_t health_update(const ppg_sample_t *sample, health_result_t *result);
#endif
