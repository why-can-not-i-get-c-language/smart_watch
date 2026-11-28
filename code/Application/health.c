#include "health.h"
#include "board_port.h"
#include <limits.h>
#include <string.h>

/* 适用于当前100Hz、平均1、18bit、双通道FIFO配置的初始工程参数。
 * 接触/幅差/平稳门限尚未实测标定，不能据此宣称腕部佩戴识别或医学精度。 */
enum {
    QUALITY_WINDOW_SAMPLES=200U, QUALITY_MIN_WINDOW_MS=1500U,
    QUALITY_MAX_WINDOW_MS=3000U, QUALITY_STALE_MS=200U,
    QUALITY_CONTACT_MIN=5000U, QUALITY_FULL_SCALE=0x3FFFFU,
    QUALITY_SATURATED=0x3FFF0U, QUALITY_MIN_SPAN=16U,
    QUALITY_MIN_AC_PPM=1000U, QUALITY_MAX_AC_PPM=200000U,
    QUALITY_ROUGHNESS_LIMIT=16U, QUALITY_MAX_BATCH=4U
};
static health_quality_state_t current;
static struct {
    uint64_t red_sum, ir_sum, red_square, ir_square, cross, red_change, ir_change;
    uint32_t red_min, red_max, ir_min, ir_max, started_ms;
    unsigned count;
} window;
static bool have_last, have_sample;
static uint32_t last_timestamp, last_red, last_ir;
static unsigned same_timestamp_samples;

static void increment(uint32_t *value)
{
    if (*value!=UINT32_MAX) ++*value;
}

static void clear_signal(health_quality_phase_t phase,watch_status_t status)
{
    memset(&window,0,sizeof(window));
    have_last=have_sample=false;
    same_timestamp_samples=0U;
    current.phase=phase;current.status=status;
    current.timestamp_ms=0U;current.window_samples=0U;
    current.red_dc=current.infrared_dc=current.red_ac_ppm=current.infrared_ac_ppm=0U;
    current.fresh=current.contact_candidate=current.ready_for_processing=false;
}

void health_quality_init(void)
{
    memset(&current,0,sizeof(current));
    clear_signal(HEALTH_QUALITY_NO_SAMPLE,WATCH_NOT_READY);
}

static uint32_t difference(uint32_t a,uint32_t b)
{
    return a>b ? a-b : b-a;
}

static bool abrupt(uint32_t next,uint32_t previous)
{
    uint32_t limit=previous/8U;
    if (limit<1024U) limit=1024U;
    return difference(next,previous)>limit;
}

static void mark_raw(const ppg_sample_t *sample)
{
    have_sample=true;
    current.timestamp_ms=sample->timestamp_ms;
    current.fresh=true;
}

static void finish_window(uint32_t timestamp)
{
    uint32_t red_span=window.red_max-window.red_min,ir_span=window.ir_max-window.ir_min;
    uint32_t duration=timestamp-window.started_ms;
    current.red_dc=(uint32_t)(window.red_sum/QUALITY_WINDOW_SAMPLES);
    current.infrared_dc=(uint32_t)(window.ir_sum/QUALITY_WINDOW_SAMPLES);
    current.red_ac_ppm=(uint32_t)((uint64_t)red_span*1000000U/current.red_dc);
    current.infrared_ac_ppm=(uint32_t)((uint64_t)ir_span*1000000U/current.infrared_dc);
    uint64_t red_variance=QUALITY_WINDOW_SAMPLES*window.red_square-window.red_sum*window.red_sum;
    uint64_t ir_variance=QUALITY_WINDOW_SAMPLES*window.ir_square-window.ir_sum*window.ir_sum;
    int64_t covariance=(int64_t)(QUALITY_WINDOW_SAMPLES*window.cross)-
                       (int64_t)(window.red_sum*window.ir_sum);
    increment(&current.completed_windows);
    bool weak=red_span<QUALITY_MIN_SPAN || ir_span<QUALITY_MIN_SPAN ||
        current.red_ac_ppm<QUALITY_MIN_AC_PPM || current.infrared_ac_ppm<QUALITY_MIN_AC_PPM ||
        red_variance==0U || ir_variance==0U;
    /* 相关度只在整窗计算；转换为float后再平方，避免64位平方溢出。
     * 不把光学不平稳归因为已经测得运动。 */
    float cov=(float)covariance;
    bool stable=covariance>0 && cov*cov>=0.64f*(float)red_variance*(float)ir_variance &&
        window.red_change<=(uint64_t)QUALITY_ROUGHNESS_LIMIT*red_span &&
        window.ir_change<=(uint64_t)QUALITY_ROUGHNESS_LIMIT*ir_span &&
        current.red_ac_ppm<=QUALITY_MAX_AC_PPM && current.infrared_ac_ppm<=QUALITY_MAX_AC_PPM &&
        duration>=QUALITY_MIN_WINDOW_MS && duration<=QUALITY_MAX_WINDOW_MS;
    current.phase=weak ? HEALTH_QUALITY_WEAK : stable ? HEALTH_QUALITY_READY : HEALTH_QUALITY_UNSTABLE;
    current.ready_for_processing=current.phase==HEALTH_QUALITY_READY;
    current.status=current.ready_for_processing ? WATCH_OK : WATCH_NOT_READY;
    memset(&window,0,sizeof(window));
}

watch_status_t health_quality_update(const ppg_sample_t *sample,uint32_t now_ms)
{
    if (sample==NULL) {
        clear_signal(HEALTH_QUALITY_BAD_DATA,WATCH_INVALID_ARGUMENT);return WATCH_INVALID_ARGUMENT;
    }
    if (!sample->valid) {
        clear_signal(HEALTH_QUALITY_NO_SAMPLE,WATCH_NOT_READY);return WATCH_NOT_READY;
    }
    if (sample->red>QUALITY_FULL_SCALE || sample->infrared>QUALITY_FULL_SCALE ||
        (uint32_t)(now_ms-sample->timestamp_ms)>=QUALITY_STALE_MS) {
        clear_signal(HEALTH_QUALITY_BAD_DATA,WATCH_INVALID_DATA);return WATCH_INVALID_DATA;
    }
    if (have_last) {
        uint32_t elapsed=sample->timestamp_ms-last_timestamp;
        if (elapsed>INT32_MAX || (elapsed==0U && same_timestamp_samples==QUALITY_MAX_BATCH)) {
            clear_signal(HEALTH_QUALITY_BAD_DATA,WATCH_INVALID_DATA);return WATCH_INVALID_DATA;
        }
        if (elapsed>=QUALITY_STALE_MS) clear_signal(HEALTH_QUALITY_WARMING,WATCH_NOT_READY);
    }
    increment(&current.processed_samples);
    if (sample->red>=QUALITY_SATURATED || sample->infrared>=QUALITY_SATURATED) {
        clear_signal(HEALTH_QUALITY_SATURATED,WATCH_NOT_READY);mark_raw(sample);return WATCH_NOT_READY;
    }
    if (sample->red<QUALITY_CONTACT_MIN || sample->infrared<QUALITY_CONTACT_MIN) {
        health_quality_phase_t phase=sample->red<QUALITY_CONTACT_MIN && sample->infrared<QUALITY_CONTACT_MIN ?
            HEALTH_QUALITY_NO_CONTACT : HEALTH_QUALITY_WEAK;
        clear_signal(phase,WATCH_NOT_READY);mark_raw(sample);return WATCH_NOT_READY;
    }
    if (have_last && (abrupt(sample->red,last_red) || abrupt(sample->infrared,last_ir)))
        clear_signal(HEALTH_QUALITY_UNSTABLE,WATCH_NOT_READY);
    if (!have_last && current.phase!=HEALTH_QUALITY_UNSTABLE) {
        current.phase=HEALTH_QUALITY_WARMING;current.status=WATCH_NOT_READY;
    }
    if (window.count==0U) {
        window.started_ms=sample->timestamp_ms;
        window.red_min=window.red_max=sample->red;
        window.ir_min=window.ir_max=sample->infrared;
    } else {
        window.red_change+=difference(sample->red,last_red);
        window.ir_change+=difference(sample->infrared,last_ir);
    }
    if (sample->red<window.red_min) window.red_min=sample->red;
    if (sample->red>window.red_max) window.red_max=sample->red;
    if (sample->infrared<window.ir_min) window.ir_min=sample->infrared;
    if (sample->infrared>window.ir_max) window.ir_max=sample->infrared;
    window.red_sum+=sample->red;window.ir_sum+=sample->infrared;
    window.red_square+=(uint64_t)sample->red*sample->red;
    window.ir_square+=(uint64_t)sample->infrared*sample->infrared;
    window.cross+=(uint64_t)sample->red*sample->infrared;
    ++window.count;current.window_samples=(uint16_t)window.count;
    if (have_last && sample->timestamp_ms==last_timestamp) ++same_timestamp_samples;
    else same_timestamp_samples=1U;
    last_red=sample->red;last_ir=sample->infrared;last_timestamp=sample->timestamp_ms;have_last=true;
    mark_raw(sample);current.contact_candidate=true;
    if (window.count==QUALITY_WINDOW_SAMPLES) finish_window(sample->timestamp_ms);
    return current.status;
}

watch_status_t health_quality_process(uint32_t now_ms,bool sensor_available)
{
    if (!sensor_available || (have_sample && (uint32_t)(now_ms-current.timestamp_ms)>=QUALITY_STALE_MS))
        clear_signal(HEALTH_QUALITY_NO_SAMPLE,WATCH_NOT_READY);
    if (!have_sample && current.phase==HEALTH_QUALITY_NO_SAMPLE) current.status=WATCH_NOT_READY;
    return current.status;
}

watch_status_t health_quality_get_state(health_quality_state_t *state)
{
    if (state==NULL) return WATCH_INVALID_ARGUMENT;
    (void)health_quality_process(board_millis(),true);
    *state=current;return WATCH_OK;
}

const char *health_quality_label(health_quality_phase_t phase)
{
    static const char *const labels[]={"NO SAMPLE","NO CONTACT","WARMING","SATURATED",
        "WEAK SIGNAL","UNSTABLE","SIGNAL READY","BAD DATA"};
    return (unsigned)phase<sizeof(labels)/sizeof(labels[0]) ? labels[phase] : "BAD DATA";
}

watch_status_t health_update(const ppg_sample_t *sample, health_result_t *result)
{
    if(result==NULL) return WATCH_INVALID_ARGUMENT;
    memset(result,0,sizeof(*result));
    if(sample==NULL) return WATCH_INVALID_ARGUMENT;
    if(!sample->valid) return WATCH_NOT_READY;
    return WATCH_NOT_IMPLEMENTED;
}
