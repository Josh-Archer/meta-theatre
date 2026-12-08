# Debug builds are not minified. Keep this file so the release build type has a rules path.

# Keep JNI entry points into libtheatre_core.so if minification is enabled.
-keep class casa.archer.metatheatre.NativeStereo3D {
    native <methods>;
}
