#pragma once

#include <cstddef>
#include <cstdint>

#ifdef __cplusplus
extern "C" {
#endif

constexpr int32_t GF_OK = 0;
constexpr int32_t GF_ERR_NULL = -1;
constexpr int32_t GF_ERR_INVALID_ARG = -2;
constexpr int32_t GF_ERR_NO_IMU = -3;
constexpr int32_t GF_ERR_COMPUTE = -4;
constexpr int32_t GF_ERR_PANIC = -5;

struct GfMotionSample {
    int64_t timestamp_ns;
    float x;
    float y;
    float z;
};

struct GfLensParams {
    float fx;
    float fy;
    float cx;
    float cy;
    float k1;
    float k2;
    float k3;
    float k4;
};

struct GfFrameWarpParams {
    int32_t row_count;
    int32_t width;
    int32_t height;
    float crop_scale;
    float fx;
    float fy;
    float cx;
    float cy;
    float k1;
    float k2;
    float k3;
    float k4;
    float readout_time_ms;
    int64_t timestamp_ns;
};

void gf_engine_init_android(void* java_vm, void* app_context);
size_t gf_engine_copy_last_error(char* out_buf, size_t max_len);

void* gf_engine_create(void);
void gf_engine_destroy(void* handle);

int32_t gf_engine_configure(
    void* handle,
    int32_t width,
    int32_t height,
    double fps,
    int32_t frame_count,
    double readout_time_ms,
    double smoothness,
    double max_zoom_percent,
    double low_pass_hz,
    double horizon_lock_amount
);

int32_t gf_engine_set_lens(
    void* handle,
    const GfLensParams* lens
);

int32_t gf_engine_load_imu(
    void* handle,
    const GfMotionSample* gyro_ptr,
    size_t gyro_count,
    const GfMotionSample* accel_ptr,
    size_t accel_count,
    int64_t sync_offset_ns,
    const char* imu_orientation
);

int32_t gf_engine_compute_frame_warp(
    void* handle,
    int32_t frame_index,
    int64_t timestamp_ns,
    float* out_row_matrices,
    size_t max_rows,
    GfFrameWarpParams* out_params
);

#ifdef __cplusplus
}  // extern "C"
#endif
