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
    let text = env.get_string(value).ok().map(Into::into);
    if text.is_none() {
        clear_pending_exception(env);
    }
    text
}

/// Never leave a Java exception pending when returning to Kotlin.
fn clear_pending_exception(env: &mut JNIEnv<'_>) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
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
            clear_pending_exception(env);
            continue;
        };
        if element.is_null() {
            continue;
        }
        let jstr = JString::from(element);
        let text: Option<String> = env.get_string(&jstr).ok().map(Into::into);
        // Release per element: ART caps the local reference table, and a long
        // label array would otherwise overflow it.
        let _ = env.delete_local_ref(jstr);
        match text {
            Some(text) => out.push(text),
            None => clear_pending_exception(env),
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

#[cfg(test)]
mod tests {
    //! Calls the real exported JNI symbols through an embedded JVM.
    //! Skips (with a message) when no JVM can be located.
    use super::*;
    use jni::objects::JObject;
    use jni::{InitArgsBuilder, JavaVM};
    use std::sync::OnceLock;
    use theatre_format::{DetectionSource, EyeOrder, StereoFormat, StereoProjection};

    fn vm() -> Option<&'static JavaVM> {
        static VM: OnceLock<Option<JavaVM>> = OnceLock::new();
        VM.get_or_init(|| {
            let args = InitArgsBuilder::new().build().ok()?;
            JavaVM::new(args).ok()
        })
        .as_ref()
    }

    struct Unpacked {
        format: i32,
        eye: i32,
        projection: i32,
        source: i32,
    }

    fn unpack(packed: i32) -> Unpacked {
        Unpacked {
            format: packed & 0xFF,
            eye: (packed >> 8) & 0xFF,
            projection: (packed >> 16) & 0xFF,
            source: (packed >> 24) & 0xFF,
        }
    }

    fn detect(
        env: &mut JNIEnv<'_>,
        video: Option<&str>,
        path: Option<&str>,
        labels: Option<&[Option<&str>]>,
    ) -> i32 {
        let class = env.find_class("java/lang/Object").unwrap();
        let video = video.map_or(JObject::null(), |v| env.new_string(v).unwrap().into());
        let path = path.map_or(JObject::null(), |v| env.new_string(v).unwrap().into());
        let array: JObject = match labels {
            None => JObject::null(),
            Some(labels) => {
                let array = env
                    .new_object_array(labels.len() as i32, "java/lang/String", JObject::null())
                    .unwrap();
                for (i, label) in labels.iter().enumerate() {
                    if let Some(label) = label {
                        let s = env.new_string(label).unwrap();
                        env.set_object_array_element(&array, i as i32, &s).unwrap();
                        env.delete_local_ref(s).unwrap();
                    }
                }
                array.into()
            }
        };
        Java_casa_archer_metatheatre_NativeStereo3D_nativeDetectStereo(
            unsafe { env.unsafe_clone() },
            class,
            JString::from(video),
            JString::from(path),
            JObjectArray::from(array),
        )
    }

    macro_rules! with_env {
        ($env:ident, $body:block) => {
            let Some(vm) = vm() else {
                eprintln!("skipping: no JVM available");
                return;
            };
            let mut guard = vm.attach_current_thread().unwrap();
            let $env = &mut *guard;
            $body
        };
    }

    #[test]
    fn all_null_arguments_are_mono() {
        with_env!(env, {
            let u = unpack(detect(env, None, None, None));
            assert_eq!(u.format, StereoFormat::Mono as i32);
            assert_eq!(u.source, DetectionSource::Default as i32);
        });
    }

    #[test]
    fn filename_and_jellyfin_precedence_cross_the_boundary() {
        with_env!(env, {
            let u = unpack(detect(env, None, Some("/m/Hugo.3D.HSBS.RL.mkv"), Some(&[])));
            assert_eq!(u.format, StereoFormat::HalfSideBySide as i32);
            assert_eq!(u.eye, EyeOrder::RightLeft as i32);
            assert_eq!(u.source, DetectionSource::Filename as i32);

            let u = unpack(detect(
                env,
                Some("FullTopAndBottom"),
                Some("Hugo.HSBS.mkv"),
                Some(&[]),
            ));
            assert_eq!(u.format, StereoFormat::FullOverUnder as i32);
            assert_eq!(u.source, DetectionSource::Jellyfin as i32);

            let u = unpack(detect(env, None, Some("Tour.180.fisheye.mkv"), None));
            assert_eq!(u.projection, StereoProjection::Fisheye as i32);
        });
    }

    #[test]
    fn null_label_elements_are_skipped_and_mv_hevc_label_wins() {
        with_env!(env, {
            let labels = [None, Some("hevc"), None, Some("MV-HEVC")];
            let u = unpack(detect(
                env,
                Some("HalfSideBySide"),
                Some("a.mkv"),
                Some(&labels),
            ));
            assert_eq!(u.format, StereoFormat::MvHevc as i32);
            assert_eq!(u.source, DetectionSource::Container as i32);
        });
    }

    #[test]
    fn thousands_of_labels_do_not_exhaust_local_references() {
        with_env!(env, {
            // Smoke test only: HotSpot grows its local table past the declared
            // capacity, so it does not fail without per-element release the
            // way ART's 512-entry cap would. It guards correctness at scale.
            env.with_local_frame(600, |env| -> jni::errors::Result<()> {
                let mut labels: Vec<Option<&str>> = vec![Some("h264"); 3000];
                labels.push(Some("mvhevc"));
                let u = unpack(detect_in_frame(env, &labels));
                assert_eq!(u.format, StereoFormat::MvHevc as i32);
                Ok(())
            })
            .unwrap();
        });
    }

    /// Like `detect`, but only keeps the array alive in the caller's frame.
    fn detect_in_frame(env: &mut JNIEnv<'_>, labels: &[Option<&str>]) -> i32 {
        let class = env.find_class("java/lang/Object").unwrap();
        let array = env
            .new_object_array(labels.len() as i32, "java/lang/String", JObject::null())
            .unwrap();
        for (i, label) in labels.iter().enumerate() {
            let s = env.new_string(label.unwrap()).unwrap();
            env.set_object_array_element(&array, i as i32, &s).unwrap();
            env.delete_local_ref(s).unwrap();
        }
        Java_casa_archer_metatheatre_NativeStereo3D_nativeDetectStereo(
            unsafe { env.unsafe_clone() },
            class,
            JString::from(JObject::null()),
            JString::from(JObject::null()),
            array,
        )
    }

    #[test]
    fn jellyfin_format_ordinals_and_unknowns() {
        with_env!(env, {
            let class = env.find_class("java/lang/Object").unwrap();
            let call = |env: &mut JNIEnv<'_>, v: Option<&str>| {
                let obj = v.map_or(JObject::null(), |v| env.new_string(v).unwrap().into());
                Java_casa_archer_metatheatre_NativeStereo3D_nativeJellyfinStereoFormat(
                    unsafe { env.unsafe_clone() },
                    unsafe { JClass::from_raw(class.as_raw()) },
                    JString::from(obj),
                )
            };
            assert_eq!(call(env, Some("MVC")), StereoFormat::Mvc as i32);
            assert_eq!(
                call(env, Some(" halfsidebyside ")),
                StereoFormat::HalfSideBySide as i32
            );
            assert_eq!(call(env, Some("bogus")), -1);
            assert_eq!(call(env, None), -1);
        });
    }
}
