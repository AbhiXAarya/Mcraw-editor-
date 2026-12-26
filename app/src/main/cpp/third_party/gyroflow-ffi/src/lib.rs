//! C-ABI bridge exposing the upstream `gyroflow_core` engine (stabilization,
//! nanosecond gyro sync, rolling-shutter correction, IMU low-pass filtering,
//! horizon lock, IMU axis orientation mapping, and lens distortion warping)
//! to RawCine C++20.

use std::any::Any;
use std::ffi::{c_char, c_void, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::slice;
use std::sync::{Mutex, Once};

use gyroflow_core::gyro_source::TimeIMU;
use gyroflow_core::lens_profile::LensProfile;
use gyroflow_core::stabilization::{ComputeParams, FrameTransform};
use gyroflow_core::StabilizationManager;

pub const GF_OK: i32 = 0;
pub const GF_ERR_NULL: i32 = -1;
pub const GF_ERR_INVALID_ARG: i32 = -2;
pub const GF_ERR_NO_IMU: i32 = -3;
pub const GF_ERR_COMPUTE: i32 = -4;
pub const GF_ERR_PANIC: i32 = -5;

static LAST_ERROR: Mutex<Option<CString>> = Mutex::new(None);
static INIT_HOOK_ONCE: Once = Once::new();
#[cfg(target_os = "android")]
static INIT_ANDROID_ONCE: Once = Once::new();

fn set_last_error(msg: impl Into<String>) {
    let raw = msg.into().replace('\0', " ");
    if let Ok(mut guard) = LAST_ERROR.lock() {
        *guard = CString::new(raw).ok();
    }
}

fn clear_last_error() {
    if let Ok(mut guard) = LAST_ERROR.lock() {
        *guard = None;
    }
}

fn format_panic_payload(payload: &(dyn Any + Send)) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "Unknown Rust panic".to_string()
    }
}

fn install_panic_hook_once() {
    INIT_HOOK_ONCE.call_once(|| {
        let prev = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            set_last_error(info.to_string());
            prev(info);
        }));
    });
}

/// C-compatible nanosecond-timestamped IMU sample matching `rawcine::MotionSample`.
#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct GfMotionSample {
    pub timestamp_ns: i64,
    pub x: f32,
    pub y: f32,
    pub z: f32,
}

/// C-compatible per-frame camera/warp configuration passed from C++ to OpenGL ES 3.2.
#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct GfFrameWarpParams {
    pub row_count: i32,
    pub width: i32,
    pub height: i32,
    pub crop_scale: f32,
    pub fx: f32,
    pub fy: f32,
    pub cx: f32,
    pub cy: f32,
    pub k1: f32,
    pub k2: f32,
    pub k3: f32,
    pub k4: f32,
    pub readout_time_ms: f32,
    pub timestamp_ns: i64,
}

/// C-compatible camera intrinsics & OpenCV fisheye distortion coefficients.
#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct GfLensParams {
    pub fx: f32,
    pub fy: f32,
    pub cx: f32,
    pub cy: f32,
    pub k1: f32,
    pub k2: f32,
    pub k3: f32,
    pub k4: f32,
}

fn sanitize_orientation(raw: Option<&str>) -> String {
    if let Some(s) = raw {
        let trimmed = s.trim();
        if trimmed.len() == 3
            && trimmed
                .chars()
                .all(|c| matches!(c, 'x' | 'y' | 'z' | 'X' | 'Y' | 'Z'))
        {
            return trimmed.to_string();
        }
    }
    "XYZ".to_string()
}

pub struct GfEngine {
    stab: StabilizationManager,
    width: usize,
    height: usize,
    fps: f64,
    frame_count: usize,
    readout_time_ms: f64,
    smoothness: f64,
    max_zoom_percent: f64,
    low_pass_hz: f64,
    horizon_lock_amount: f64,
    lens: GfLensParams,
    has_imu: bool,
}

impl GfEngine {
    fn new() -> Self {
        let stab = StabilizationManager::default();
        Self {
            stab,
            width: 0,
            height: 0,
            fps: 30.0,
            frame_count: 0,
            readout_time_ms: 0.0,
            smoothness: 0.5,
            max_zoom_percent: 125.0,
            low_pass_hz: 0.0,
            horizon_lock_amount: 0.0,
            lens: GfLensParams {
                fx: 1000.0,
                fy: 1000.0,
                cx: 0.0,
                cy: 0.0,
                k1: 0.0,
                k2: 0.0,
                k3: 0.0,
                k4: 0.0,
            },
            has_imu: false,
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn configure(
        &mut self,
        width: i32,
        height: i32,
        fps: f64,
        frame_count: i32,
        readout_time_ms: f64,
        smoothness: f64,
        max_zoom_percent: f64,
        low_pass_hz: f64,
        horizon_lock_amount: f64,
    ) -> i32 {
        if width <= 0 || height <= 0 || fps <= 0.0 || frame_count <= 0 {
            return GF_ERR_INVALID_ARG;
        }
        self.width = width as usize;
        self.height = height as usize;
        self.fps = fps;
        self.frame_count = frame_count as usize;
        self.readout_time_ms = readout_time_ms.max(0.0);
        self.smoothness = smoothness.clamp(0.0, 1.0);
        self.max_zoom_percent = max_zoom_percent.clamp(100.0, 200.0);
        self.low_pass_hz = low_pass_hz.clamp(0.0, 500.0);
        self.horizon_lock_amount = horizon_lock_amount.clamp(0.0, 1.0);

        let duration_ms = (self.frame_count as f64 / self.fps) * 1000.0;
        {
            let mut params = self.stab.params.write();
            params.fps = self.fps;
            params.frame_count = self.frame_count;
            params.duration_ms = duration_ms;
            params.frame_readout_time = self.readout_time_ms;
            params.size = (self.width, self.height);
            params.output_size = (self.width, self.height);
            params.max_zoom = Some(self.max_zoom_percent);
            params.adaptive_zoom_window = 4.0;
        }
        self.stab.init_size();
        {
            let mut smoothing = self.stab.smoothing.write();
            let lock_percent = self.horizon_lock_amount * 100.0;
            {
                let method = smoothing.current_mut();
                method.set_parameter("smoothness", self.smoothness);
                method.set_parameter("horizon_lock_amount", lock_percent);
            }
            smoothing.horizon_lock.lock_enabled = lock_percent > 0.1;
            smoothing.horizon_lock.horizonlockpercent = lock_percent;
            smoothing.horizon_lock.horizonroll = 0.0;
        }
        {
            let mut gyro_src = self.stab.gyro.write();
            gyro_src.imu_transforms.imu_lpf = self.low_pass_hz;
        }
        self.stab.recompute_blocking();
        GF_OK
    }

    fn set_lens(&mut self, lens: GfLensParams) -> i32 {
        if lens.fx <= 0.0 || lens.fy <= 0.0 {
            return GF_ERR_INVALID_ARG;
        }
        self.lens = lens;

        let mut profile = LensProfile::default();
        profile.calib_dimension.w = self.width;
        profile.calib_dimension.h = self.height;
        profile.input_horizontal_stretch = 1.0;
        profile.input_vertical_stretch = 1.0;
        profile.fisheye_params.camera_matrix = vec![
            [lens.fx as f64, 0.0, lens.cx as f64],
            [0.0, lens.fy as f64, lens.cy as f64],
            [0.0, 0.0, 1.0],
        ];
        profile.fisheye_params.distortion_coeffs = vec![
            lens.k1 as f64,
            lens.k2 as f64,
            lens.k3 as f64,
            lens.k4 as f64,
        ];
        *self.stab.lens.write() = profile;
        self.stab.recompute_blocking();
        GF_OK
    }

    fn load_imu(
        &mut self,
        gyro: &[GfMotionSample],
        accel: &[GfMotionSample],
        sync_offset_ns: i64,
        imu_orientation: &str,
    ) -> i32 {
        if gyro.is_empty() {
            return GF_ERR_NO_IMU;
        }

        const RAD_TO_DEG: f64 = 57.29577951308232;
        const ACCEL_G_INV: f64 = 1.0 / 9.80665;

        let mut raw_imu = Vec::with_capacity(gyro.len());
        let mut accel_idx = 0usize;
        let base_ts_ns = gyro[0].timestamp_ns;

        for g in gyro {
            let mut acc_opt = None;
            if !accel.is_empty() {
                while accel_idx + 1 < accel.len()
                    && (accel[accel_idx + 1].timestamp_ns - g.timestamp_ns).abs()
                        <= (accel[accel_idx].timestamp_ns - g.timestamp_ns).abs()
                {
                    accel_idx += 1;
                }
                let a = accel[accel_idx];
                acc_opt = Some([
                    a.x as f64 * ACCEL_G_INV,
                    a.y as f64 * ACCEL_G_INV,
                    a.z as f64 * ACCEL_G_INV,
                ]);
            }

            // Apply sync_offset_ns once here; compute_frame_warp receives raw frame timestamp.
            let rel_ms = ((g.timestamp_ns - base_ts_ns) + sync_offset_ns) as f64 * 1e-6;
            raw_imu.push(TimeIMU {
                timestamp_ms: rel_ms,
                gyro: Some([
                    g.x as f64 * RAD_TO_DEG,
                    g.y as f64 * RAD_TO_DEG,
                    g.z as f64 * RAD_TO_DEG,
                ]),
                accl: acc_opt,
                magn: None,
            });
        }

        {
            let mut gyro_src = self.stab.gyro.write();
            gyro_src.imu_transforms.imu_orientation = Some(imu_orientation.to_string());
            gyro_src.imu_transforms.imu_lpf = self.low_pass_hz;
            {
                let mut md = gyro_src.file_metadata.0.write();
                md.imu_orientation = Some(imu_orientation.to_string());
                md.raw_imu = raw_imu;
            }
            gyro_src.apply_transforms();
        }
        self.has_imu = true;
        self.stab.recompute_blocking();
        GF_OK
    }

    fn compute_frame_warp(
        &self,
        frame_index: i32,
        timestamp_ns: i64,
        out_matrices: &mut [f32],
        max_rows: usize,
        out_params: &mut GfFrameWarpParams,
    ) -> i32 {
        if !self.has_imu || frame_index < 0 || max_rows == 0 {
            return GF_ERR_NO_IMU;
        }
        let timestamp_ms = timestamp_ns as f64 * 1e-6;
        let compute_params = ComputeParams::from_manager(&self.stab);
        let transform = FrameTransform::at_timestamp(
            &compute_params,
            timestamp_ms,
            frame_index as usize,
        );

        let rows = transform.matrices.len().min(max_rows);
        if out_matrices.len() < rows * 9 {
            return GF_ERR_INVALID_ARG;
        }

        for r in 0..rows {
            // Copy leading 3x3 homography matrix in row-major order.
            let m = &transform.matrices[r];
            let base = r * 9;
            out_matrices[base..base + 9].copy_from_slice(&[
                m[0], m[1], m[2],
                m[3], m[4], m[5],
                m[6], m[7], m[8],
            ]);
        }

        *out_params = GfFrameWarpParams {
            row_count: rows as i32,
            width: self.width as i32,
            height: self.height as i32,
            crop_scale: (1.0 / transform.fov.max(1e-4)) as f32,
            fx: self.lens.fx,
            fy: self.lens.fy,
            cx: self.lens.cx,
            cy: self.lens.cy,
            k1: self.lens.k1,
            k2: self.lens.k2,
            k3: self.lens.k3,
            k4: self.lens.k4,
            readout_time_ms: self.readout_time_ms as f32,
            timestamp_ns,
        };

        GF_OK
    }
}

#[no_mangle]
pub extern "C" fn gf_engine_init_android(java_vm: *mut c_void, app_context: *mut c_void) {
    install_panic_hook_once();
    if java_vm.is_null() || app_context.is_null() {
        set_last_error("gf_engine_init_android received null JavaVM or Application Context");
        return;
    }
    #[cfg(target_os = "android")]
    {
        INIT_ANDROID_ONCE.call_once(|| unsafe {
            ndk_context::initialize_android_context(java_vm, app_context);
        });
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (java_vm, app_context);
    }
}

#[no_mangle]
pub extern "C" fn gf_engine_copy_last_error(out_buf: *mut c_char, max_len: usize) -> usize {
    if out_buf.is_null() || max_len == 0 {
        return 0;
    }
    let guard = match LAST_ERROR.lock() {
        Ok(g) => g,
        Err(_) => return 0,
    };
    let Some(ref cstr) = *guard else {
        unsafe {
            *out_buf = 0;
        }
        return 0;
    };
    let bytes = cstr.as_bytes();
    let copy_len = bytes.len().min(max_len - 1);
    unsafe {
        ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, out_buf, copy_len);
        *out_buf.add(copy_len) = 0;
    }
    copy_len
}

#[no_mangle]
pub extern "C" fn gf_engine_create() -> *mut c_void {
    install_panic_hook_once();
    clear_last_error();
    match catch_unwind(|| Box::into_raw(Box::new(GfEngine::new())) as *mut c_void) {
        Ok(ptr) => ptr,
        Err(payload) => {
            let has_hook_msg = LAST_ERROR.lock().ok().and_then(|g| g.clone()).is_some();
            if !has_hook_msg {
                set_last_error(format_panic_payload(&*payload));
            }
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "C" fn gf_engine_destroy(handle: *mut c_void) {
    if handle.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        drop(Box::from_raw(handle as *mut GfEngine));
    }));
}

#[no_mangle]
pub extern "C" fn gf_engine_configure(
    handle: *mut c_void,
    width: i32,
    height: i32,
    fps: f64,
    frame_count: i32,
    readout_time_ms: f64,
    smoothness: f64,
    max_zoom_percent: f64,
    low_pass_hz: f64,
    horizon_lock_amount: f64,
) -> i32 {
    if handle.is_null() {
        return GF_ERR_NULL;
    }
    catch_unwind(AssertUnwindSafe(|| unsafe {
        let engine = &mut *(handle as *mut GfEngine);
        engine.configure(
            width,
            height,
            fps,
            frame_count,
            readout_time_ms,
            smoothness,
            max_zoom_percent,
            low_pass_hz,
            horizon_lock_amount,
        )
    }))
    .unwrap_or(GF_ERR_PANIC)
}

#[no_mangle]
pub extern "C" fn gf_engine_set_lens(handle: *mut c_void, lens: *const GfLensParams) -> i32 {
    if handle.is_null() || lens.is_null() {
        return GF_ERR_NULL;
    }
    catch_unwind(AssertUnwindSafe(|| unsafe {
        let engine = &mut *(handle as *mut GfEngine);
        engine.set_lens(*lens)
    }))
    .unwrap_or(GF_ERR_PANIC)
}

#[no_mangle]
pub extern "C" fn gf_engine_load_imu(
    handle: *mut c_void,
    gyro_ptr: *const GfMotionSample,
    gyro_count: usize,
    accel_ptr: *const GfMotionSample,
    accel_count: usize,
    sync_offset_ns: i64,
    imu_orientation_ptr: *const c_char,
) -> i32 {
    if handle.is_null() || (gyro_count > 0 && gyro_ptr.is_null()) {
        return GF_ERR_NULL;
    }
    catch_unwind(AssertUnwindSafe(|| unsafe {
        let engine = &mut *(handle as *mut GfEngine);
        let gyro = if gyro_count > 0 {
            slice::from_raw_parts(gyro_ptr, gyro_count)
        } else {
            &[]
        };
        let accel = if accel_count > 0 && !accel_ptr.is_null() {
            slice::from_raw_parts(accel_ptr, accel_count)
        } else {
            &[]
        };
        let orient_str = if !imu_orientation_ptr.is_null() {
            CStr::from_ptr(imu_orientation_ptr).to_str().ok()
        } else {
            None
        };
        let orient = sanitize_orientation(orient_str);
        engine.load_imu(gyro, accel, sync_offset_ns, &orient)
    }))
    .unwrap_or(GF_ERR_PANIC)
}

#[no_mangle]
pub extern "C" fn gf_engine_compute_frame_warp(
    handle: *mut c_void,
    frame_index: i32,
    timestamp_ns: i64,
    out_row_matrices: *mut f32,
    max_rows: usize,
    out_params: *mut GfFrameWarpParams,
) -> i32 {
    if handle.is_null() || out_row_matrices.is_null() || out_params.is_null() {
        return GF_ERR_NULL;
    }
    catch_unwind(AssertUnwindSafe(|| unsafe {
        let engine = &*(handle as *mut GfEngine);
        let matrices = slice::from_raw_parts_mut(out_row_matrices, max_rows * 9);
        engine.compute_frame_warp(frame_index, timestamp_ns, matrices, max_rows, &mut *out_params)
    }))
    .unwrap_or(GF_ERR_PANIC)
}
