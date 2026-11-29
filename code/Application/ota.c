#include "ota.h"
#include "board_config.h"
#include "crc32.h"
#include <string.h>
static uint16_t get16(const uint8_t *p)
{return (uint16_t)((uint16_t)p[0]|((uint16_t)p[1]<<8U));}
static uint32_t get32(const uint8_t *p)
{return (uint32_t)p[0]|((uint32_t)p[1]<<8U)|((uint32_t)p[2]<<16U)|((uint32_t)p[3]<<24U);}
static void put16(uint8_t *p,uint16_t n)
{p[0]=(uint8_t)n;p[1]=(uint8_t)(n>>8U);}
static void put32(uint8_t *p,uint32_t n)
{for(unsigned i=0U;i<4U;++i)p[i]=(uint8_t)(n>>(8U*i));}

watch_status_t ota_parse_manifest(const uint8_t *data,size_t length,ota_manifest_t *manifest)
{
    if(manifest==NULL)return WATCH_INVALID_ARGUMENT;
    memset(manifest,0,sizeof(*manifest));
    if(data==NULL || length!=OTA_MANIFEST_BYTES)return WATCH_INVALID_ARGUMENT;
    if(memcmp(data,"SWOTA001",8U)!=0 || get16(data+8U)!=1U || get16(data+10U)!=64U ||
       get16(data+12U)!=1U || get16(data+14U)!=0U || get32(data+16U)!=WATCH_APP_BASE ||
       get32(data+20U)<8U || get32(data+20U)>WATCH_APP_SIZE || get32(data+20U)%4U!=0U ||
       get32(data+28U)==0U || data[32]==0U || data[32]>23U || data[33]!=0U ||
       data[34]!=0U || data[35]!=0U)return WATCH_INVALID_DATA;
    for(unsigned i=0U;i<24U;++i) {
        if(i<data[32] ? (data[36U+i]<0x21U || data[36U+i]>0x7EU) : data[36U+i]!=0U)
            return WATCH_INVALID_DATA;
    }
    uint32_t crc=0U;(void)crc32_compute(data,60U,&crc);
    if(crc!=get32(data+60U))return WATCH_INVALID_DATA;
    manifest->image_size=get32(data+20U);manifest->image_crc=get32(data+24U);
    manifest->version_code=get32(data+28U);manifest->header_crc=crc;
    manifest->version_length=data[32];memcpy(manifest->version,data+36U,data[32]);
    return WATCH_OK;
}

void ota_query_payload(uint8_t data[OTA_QUERY_BYTES])
{
    memset(data,0,OTA_QUERY_BYTES);data[0]=1U;
    data[1]=0U;data[2]=1U; /* DISABLED / BOOT_MISSING；不是空闲可升级。 */
    put16(data+8U,1U);put32(data+12U,WATCH_APP_BASE);put32(data+16U,WATCH_APP_SIZE);
    put16(data+20U,OTA_CHUNK_BYTES);put16(data+22U,OTA_MANIFEST_BYTES);
    put32(data+100U,WATCH_BOOT_BASE); /* 当前真实单App链接起点。 */
    put16(data+104U,1U); /* 预留的镜像/元数据契约版本。 */
}

/* 未存在独立Boot目标前不开放Flash写入及复位安装。 */
watch_status_t ota_begin(uint32_t size, uint32_t crc)
{
    if(size==0U || size>WATCH_APP_SIZE) return WATCH_INVALID_ARGUMENT;
    (void)crc;
    return WATCH_NOT_IMPLEMENTED;
}

watch_status_t ota_write(uint32_t offset, const uint8_t *data, size_t length)
{
    if(data==NULL || length==0U || offset>=WATCH_APP_SIZE || length>WATCH_APP_SIZE-offset) return WATCH_INVALID_ARGUMENT;
    return WATCH_NOT_IMPLEMENTED;
}

watch_status_t ota_finish(void)
{
    return WATCH_NOT_IMPLEMENTED;
}
