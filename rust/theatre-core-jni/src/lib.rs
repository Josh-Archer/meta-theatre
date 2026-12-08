//! JNI bridge exposing `theatre-format` to Kotlin (`casa.archer.metatheatre.NativeStereo3D`).

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::jint;
use jni::JNIEnv;
use theatre_format::{detect_stereo, jellyfin_stereo_format, DetectedStereo};

fn read_optional_jstring(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
    if value.is_null() {
        return None;
    }
    env.get_string(value).ok().map(Into::into)
}

fn read_string_array(env: &mut JNIEnv<'_>, array: &JObjectArray<'_>) -> Vec<String> {
    if array.is_null() {
        return Vec::new();
    }
    let Ok(len) = env.get_array_length(array) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for index in 0..len {
        let Ok(element) = env.get_object_array_element(array, index) else {
            continue;
        };
        if element.is_null() {
            continue;
        }
        let jstr = JString::from(element);
        let text: Option<String> = env.get_string(&jstr).ok().map(Into::into);
        if let Some(text) = text {
            out.push(text);
        }
    }
    out
}

/// Maps a Jellyfin `Video3DFormat` string to a `StereoFormat` ordinal, or `-1` if unrecognized.
#[no_mangle]
pub extern "system" fn Java_casa_archer_metatheatre_NativeStereo3D_nativeJellyfinStereoFormat(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    value: JString<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let text = read_optional_jstring(&mut env, &value);
        match jellyfin_stereo_format(text.as_deref()) {
            Some(format) => format as jint,
            None => -1,
        }
    }))
    .unwrap_or(-1)
}

/// Detects stereo format, eye order, projection, and source, returning a packed 32-bit int.
#[no_mangle]
pub extern "system" fn Java_casa_archer_metatheatre_NativeStereo3D_nativeDetectStereo(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    video_3d_format: JString<'_>,
    path: JString<'_>,
    stream_labels: JObjectArray<'_>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let video_3d = read_optional_jstring(&mut env, &video_3d_format);
        let file_path = read_optional_jstring(&mut env, &path);
        let labels = read_string_array(&mut env, &stream_labels);
        detect_stereo(video_3d.as_deref(), file_path.as_deref(), &labels).pack_i32()
    }))
    .unwrap_or_else(|_| DetectedStereo::MONO.pack_i32())
}
