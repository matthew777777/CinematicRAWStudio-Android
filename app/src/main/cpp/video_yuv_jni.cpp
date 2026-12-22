// SPDX-License-Identifier: AGPL-3.0-or-later
#include <jni.h>
#include "video_yuv.h"

/** 0, or a negative code when the planes, tables or output do not have the promised size. */
extern "C" JNIEXPORT jint JNICALL
Java_com_matthew_crs_project_VideoYuv_nativeConvert(JNIEnv* env, jclass, jobjectArray planes, jintArray strides, jint bits,
    jint cropX, jint cropY, jint width, jint height, jint rotation, jboolean fullRange, jfloat kr, jfloat kb,
    jfloatArray lut, jfloat lutLow, jfloat lutHigh, jfloatArray matrix, jfloat hlgPeak, jobject output, jint outWidth, jint outHeight) {
    if (!planes || !strides || !lut || !matrix || !output || env->GetArrayLength(planes) != 3 || env->GetArrayLength(strides) != 6 ||
        env->GetArrayLength(matrix) != 9 || env->GetArrayLength(lut) < 2 || !(lutHigh > lutLow)) return -1;
    if ((bits != 8 && bits != 10) || cropX < 0 || cropY < 0 || width < 2 || height < 2 || outWidth < 2 || outHeight < 2) return -2;
    const bool turned = rotation == 90 || rotation == 270;
    if ((turned ? outHeight : outWidth) > width || (turned ? outWidth : outHeight) > height) return -2;
    jint s[6]; env->GetIntArrayRegion(strides, 0, 6, s);
    crs::YuvPlane p[3];
    const int bytes = bits > 8 ? 2 : 1;
    for (int i = 0; i < 3; ++i) {
        jobject buffer = env->GetObjectArrayElement(planes, i);
        if (!buffer) return -3;
        p[i] = {static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer)), s[i * 2], s[i * 2 + 1]};
        const int right = cropX + width, bottom = cropY + height;
        const bool fits = crs::yuvPlaneFits(p[i], i ? (right + 1) / 2 : right, i ? (bottom + 1) / 2 : bottom, bytes, env->GetDirectBufferCapacity(buffer));
        env->DeleteLocalRef(buffer);
        if (!fits) return -3;
    }
    auto* out = static_cast<uint16_t*>(env->GetDirectBufferAddress(output));
    if (!out || env->GetDirectBufferCapacity(output) < int64_t(outWidth) * outHeight * 8) return -4;
    std::vector<float> table(env->GetArrayLength(lut));
    env->GetFloatArrayRegion(lut, 0, jsize(table.size()), table.data());
    crs::YuvConversion c{fullRange == JNI_TRUE, kr, kb, table.data(), int(table.size()), lutLow, lutHigh, {}, hlgPeak, rotation};
    env->GetFloatArrayRegion(matrix, 0, 9, c.matrix);
    crs::convertYuv({p[0], p[1], p[2], cropX, cropY, width, height, bits, bits > 8 ? 16 - bits : 0}, c, out, outWidth, outHeight,
        std::min(8u, std::max(1u, std::thread::hardware_concurrency())));
    return 0;
}
