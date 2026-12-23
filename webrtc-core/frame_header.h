#ifndef GENDEV_FRAME_HEADER_H
#define GENDEV_FRAME_HEADER_H

#include <stdint.h>

// Wire protocol (big-endian on TCP port 47471)
// Total header size: 13 bytes
//   [0]      uint8_t  type          (0x01=SPS/PPS, 0x02=IDR, 0x03=P-frame, 0x04=PCM16, 0x05=JSON, 0x06=JPEG)
//   [1..8]   int64_t  timestamp_us  monotonic presentation timestamp in microseconds
//   [9..12]  uint32_t payload_size  bytes immediately following header

enum GendevPacketType {
    GENDEV_PKT_CONFIG   = 0x01,
    GENDEV_PKT_KEYFRAME = 0x02,
    GENDEV_PKT_FRAME    = 0x03,
    GENDEV_PKT_AUDIO    = 0x04,
    GENDEV_PKT_JSON     = 0x05,
    GENDEV_PKT_JPEG     = 0x06,
};

#define GENDEV_UDP_DISCOVERY_PORT 47470
#define GENDEV_TCP_STREAM_PORT    47471
#define GENDEV_HTTP_MJPEG_PORT    47472
#define GENDEV_MAX_SLOTS          8

#endif // GENDEV_FRAME_HEADER_H
