#include "CastX265.h"
#include <stdlib.h>
#include <string.h>
#include <x265.h>

enum { width = 720, height = 1280, maxBytes = 1024 * 1024 };

struct CastX265 {
    x265_encoder *encoder;
    x265_picture input;
    CMVideoFormatDescriptionRef format;
    uint8_t u[height / 2][width / 2];
    uint8_t v[height / 2][width / 2];
    uint8_t output[maxBytes];
};

static CastX265 *open_encoder(int fps, bool material)
{
    CastX265 *s = calloc(1, sizeof(*s));
    if (!s) return NULL;
    x265_param p;
    if (x265_param_default_preset(&p, material ? "veryfast" : "ultrafast", "zerolatency") < 0) {
        free(s);
        return NULL;
    }
    // Match the Android display preset. Use one worker and no wavefront
    // partitioning to limit the working set in the ReplayKit extension.
    p.sourceWidth = width;
    p.sourceHeight = height;
    p.fpsNum = fps;
    p.fpsDenom = 1;
    p.maxCUSize = 32;
    p.maxSlices = 1;
    p.bframes = 0;
    p.frameNumThreads = 1;
    p.bEnableWavefront = 0;
    strcpy(p.numaPools, "none");
    p.logLevel = X265_LOG_NONE;
    if (material) {
        // Android HevcEncoder.material, with the editor's Rec.709 video range.
        p.rc.rateControlMode = X265_RC_CRF;
        p.rc.rfConstant = 21;
        p.rc.vbvMaxBitrate = p.rc.vbvBufferSize = 14000;
        p.maxNumReferences = 2;
        p.vui.bEnableVideoSignalTypePresentFlag = 1;
        p.vui.bEnableVideoFullRangeFlag = 0;
        p.vui.bEnableColorDescriptionPresentFlag = 1;
        p.vui.matrixCoeffs = p.vui.colorPrimaries = p.vui.transferCharacteristics = 1;
    } else {
        p.rc.rateControlMode = X265_RC_ABR;
        p.rc.bitrate = 1800;
        p.rc.vbvMaxBitrate = 2400;
        p.rc.vbvBufferSize = 1200;
    }
    p.keyframeMax = fps * 2;
    p.bOpenGOP = 0;
    p.bRepeatHeaders = !material;
    p.bEmitInfoSEI = 0;
    // CastWire expects a four-byte big-endian size before every NAL.
    p.bAnnexB = 0;
    s->encoder = x265_encoder_open(&p);
    if (!s->encoder) {
        free(s);
        return NULL;
    }
    x265_picture_init(&p, &s->input);
    s->input.planes[1] = s->u;
    s->input.planes[2] = s->v;
    s->input.stride[1] = s->input.stride[2] = width / 2;
    return s;
}

CastX265 *cast_x265_open(void)
{
    return open_encoder(15, false);
}

CastX265 *cast_x265_open_material(int fps)
{
    if (fps < 1 || fps > 60) return NULL;
    CastX265 *s = open_encoder(fps, true);
    if (!s) return NULL;
    x265_nal *units = NULL;
    uint32_t count = 0;
    if (x265_encoder_headers(s->encoder, &units, &count) < 0 || count != 3) goto fail;
    const uint8_t *sets[3];
    size_t sizes[3];
    for (int i = 0; i < 3; i++) {
        if (units[i].type != NAL_UNIT_VPS + i || units[i].sizeBytes <= 4) goto fail;
        sets[i] = units[i].payload + 4;
        sizes[i] = units[i].sizeBytes - 4;
    }
    if (CMVideoFormatDescriptionCreateFromHEVCParameterSets(NULL, 3, sets, sizes, 4, NULL,
                                                            &s->format) != noErr) goto fail;
    return s;

fail:
    cast_x265_close(s);
    return NULL;
}

size_t cast_x265_encode(CastX265 *s, const uint8_t *y, size_t yStride,
                        const uint8_t *uv, size_t uvStride, const uint8_t **output)
{
    if (!s || !y || !uv || !output || yStride < width || uvStride < width ||
        yStride > INT32_MAX || uvStride > INT32_MAX) return 0;
    // Use the locked luma plane directly. Convert only the interleaved chroma.
    s->input.planes[0] = (void *)y;
    s->input.stride[0] = (int)yStride;
    for (int row = 0; row < height / 2; ++row) {
        for (int x = 0; x < width / 2; ++x) {
            s->u[row][x] = uv[2 * x];
            s->v[row][x] = uv[2 * x + 1];
        }
        uv += uvStride;
    }
    x265_nal *units = NULL;
    uint32_t count = 0;
    int result = x265_encoder_encode(s->encoder, &units, &count, &s->input, NULL);
    s->input.planes[0] = NULL;
    if (result != 1) return 0;
    s->input.pts++;
    size_t size = 0;
    for (uint32_t i = 0; i < count; i++) {
        if (units[i].sizeBytes > maxBytes - size) return 0;
        memcpy(s->output + size, units[i].payload, units[i].sizeBytes);
        size += units[i].sizeBytes;
    }
    *output = s->output;
    return size;
}

CMSampleBufferRef cast_x265_copy_material_sample(CastX265 *s, CVPixelBufferRef image,
                                                CMTime pts, CMTime duration)
{
    if (!s || !s->format || !image || CVPixelBufferGetWidth(image) != width ||
        CVPixelBufferGetHeight(image) != height ||
        CVPixelBufferGetPixelFormatType(image) != kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange ||
        CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return NULL;
    const uint8_t *data = NULL;
    size_t bytes = cast_x265_encode(s,
        CVPixelBufferGetBaseAddressOfPlane(image, 0), CVPixelBufferGetBytesPerRowOfPlane(image, 0),
        CVPixelBufferGetBaseAddressOfPlane(image, 1), CVPixelBufferGetBytesPerRowOfPlane(image, 1), &data);
    CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly);
    if (bytes < 6) return NULL;

    CMBlockBufferRef block = NULL;
    CMSampleBufferRef sample = NULL;
    CMSampleTimingInfo timing = {duration, pts, pts};
    if (CMBlockBufferCreateWithMemoryBlock(NULL, NULL, bytes, NULL, NULL, 0, bytes, 0, &block) != noErr)
        return NULL;
    if (CMBlockBufferReplaceDataBytes(data, block, 0, bytes) == noErr)
        CMSampleBufferCreateReady(NULL, block, s->format, 1, 1, &timing, 1, &bytes, &sample);
    CFRelease(block);
    // A closed GOP starts with an IRAP NAL. Mark every other sample non-sync
    // so the MP4 sync table only points at independently decodable frames.
    unsigned type = (data[4] >> 1) & 63;
    if (sample && !(type >= 16 && type <= 23)) {
        CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample, true);
        CFMutableDictionaryRef flags = (CFMutableDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
        CFDictionarySetValue(flags, kCMSampleAttachmentKey_NotSync, kCFBooleanTrue);
    }
    return sample;
}

void cast_x265_close(CastX265 *s)
{
    if (!s) return;
    if (s->format) CFRelease(s->format);
    x265_encoder_close(s->encoder);
    free(s);
}
