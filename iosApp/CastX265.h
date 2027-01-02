#ifndef EPASS_CAST_X265_H
#define EPASS_CAST_X265_H
#include <CoreMedia/CoreMedia.h>
#include <stdint.h>
#include <stddef.h>

// Single-owner encoder. Output remains valid until the next encode or close.
typedef struct CastX265 CastX265;
CastX265 *cast_x265_open(void);
void cast_x265_close(CastX265 *encoder);
size_t cast_x265_encode(CastX265 *encoder, const uint8_t *y, size_t yStride,
                        const uint8_t *uv, size_t uvStride, const uint8_t **output);

// The MP4 muxer needs an hvc1 sample with the parameter sets in the format
// description and only the encoded picture in the sample buffer.
CastX265 *cast_x265_open_material(int fps);
CMSampleBufferRef cast_x265_copy_material_sample(CastX265 *encoder, CVPixelBufferRef image,
                                                CMTime pts, CMTime duration) CF_RETURNS_RETAINED;
#endif
