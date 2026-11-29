#ifndef WATCH_OTA_H
#define WATCH_OTA_H
#include "watch_types.h"
/* APP-08线上契约固定；当前单App布局不具备安装器，能力必须报告为0。 */
#define OTA_MANIFEST_BYTES 64U
#define OTA_CHUNK_BYTES 96U
#define OTA_QUERY_BYTES 108U
typedef struct {
    uint32_t image_size,image_crc,version_code,header_crc;
    uint8_t version_length;
    char version[24];
} ota_manifest_t;
watch_status_t ota_parse_manifest(const uint8_t *data,size_t length,ota_manifest_t *manifest);
void ota_query_payload(uint8_t data[OTA_QUERY_BYTES]);
/* 下列兼容入口仍明确拒绝写入，不能把头部校验成功当作传输或安装成功。 */
watch_status_t ota_begin(uint32_t size, uint32_t crc);
watch_status_t ota_write(uint32_t offset, const uint8_t *data, size_t length);
watch_status_t ota_finish(void);
#endif
