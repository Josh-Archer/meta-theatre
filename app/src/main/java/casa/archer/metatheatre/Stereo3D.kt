package casa.archer.metatheatre

import com.meta.spatial.runtime.StereoMode

/**
 * Stereoscopic format detection backed by the shared Rust core
 * (`rust/theatre-format` via `theatre_core` JNI), aligned with questkit's
 * `xr-video::format` (DeskQuest#220) and quest-jellyfin-3d's
 * `quest-jellyfin-player::format` (PR #38).
 *
 * Precedence, applied independently of projection: an MV-HEVC stream/filename
 * label wins, then Jellyfin's `Video3DFormat`, then filename packing tags,
 * then mono/flat. Detection never opens the file and does not imply the
 * decoder can play the result.
 *
 * Note: enum declaration order matches the wire ordinals in `theatre-format`.
 */
enum class StereoFormat {
    MONO, HALF_SIDE_BY_SIDE, FULL_SIDE_BY_SIDE, HALF_OVER_UNDER, FULL_OVER_UNDER,
    MVC, MV_HEVC, UNSPECIFIED_3D,
}

/** Which half of a packed frame holds the left eye. */
enum class EyeOrder { LEFT_RIGHT, RIGHT_LEFT, TOP_BOTTOM, BOTTOM_TOP }

enum class StereoProjection { FLAT, EQUIRECT_180, EQUIRECT_360, FISHEYE }

enum class DetectionSource { JELLYFIN, FILENAME, CONTAINER, DEFAULT }

data class DetectedStereo(
    val format: StereoFormat = StereoFormat.MONO,
    val eyeOrder: EyeOrder = EyeOrder.LEFT_RIGHT,
    val projection: StereoProjection = StereoProjection.FLAT,
    val source: DetectionSource = DetectionSource.DEFAULT,
) {
    val isStereo: Boolean get() = format != StereoFormat.MONO
    val label: String
        get() = when (format) {
            StereoFormat.MONO -> ""
            StereoFormat.HALF_SIDE_BY_SIDE -> "3D HSBS"
            StereoFormat.FULL_SIDE_BY_SIDE -> "3D FSBS"
            StereoFormat.HALF_OVER_UNDER -> "3D HOU"
            StereoFormat.FULL_OVER_UNDER -> "3D FOU"
            StereoFormat.MVC -> "3D MVC"
            StereoFormat.MV_HEVC -> "3D MV-HEVC"
            StereoFormat.UNSPECIFIED_3D -> "3D"
        } + if (swapsEyes(format, eyeOrder)) " · right eye first, shown in 2D" else ""

    companion object {
        val MONO = DetectedStereo()
    }
}

/** Map every Jellyfin `Video3DFormat` spelling; unknown values return null. */
fun jellyfinStereoFormat(value: String?): StereoFormat? {
    val ordinal = NativeStereo3D.nativeJellyfinStereoFormat(value)
    return StereoFormat.entries.getOrNull(ordinal)
}

/**
 * Detect packing, eye order, and projection for one item. [streamLabels] are
 * the codec/profile strings of the item's video streams, used only for the
 * MV-HEVC check (an ordinary `hevc` label never matches).
 */
fun detectStereo(
    video3dFormat: String?,
    path: String?,
    streamLabels: List<String> = emptyList(),
): DetectedStereo {
    val packed = NativeStereo3D.nativeDetectStereo(
        video3dFormat,
        path,
        streamLabels.toTypedArray(),
    )
    return DetectedStereo(
        format = StereoFormat.entries.getOrElse(packed and 0xFF) { StereoFormat.MONO },
        eyeOrder = EyeOrder.entries.getOrElse((packed ushr 8) and 0xFF) { EyeOrder.LEFT_RIGHT },
        projection = StereoProjection.entries.getOrElse((packed ushr 16) and 0xFF) { StereoProjection.FLAT },
        source = DetectionSource.entries.getOrElse((packed ushr 24) and 0xFF) { DetectionSource.DEFAULT },
    )
}

/**
 * True when a packed frame holds the right eye first (right-left, or bottom-top). The panel's
 * stereo modes only know left-right and top-bottom, so these titles cannot be shown in 3D yet.
 */
fun swapsEyes(format: StereoFormat, eyeOrder: EyeOrder): Boolean = when (format) {
    StereoFormat.HALF_SIDE_BY_SIDE, StereoFormat.FULL_SIDE_BY_SIDE -> eyeOrder == EyeOrder.RIGHT_LEFT
    StereoFormat.HALF_OVER_UNDER, StereoFormat.FULL_OVER_UNDER -> eyeOrder == EyeOrder.BOTTOM_TOP
    else -> false
}

/**
 * Route a detected format to the video panel's stereo mode, if it has one.
 *
 * Meta Spatial SDK's [StereoMode] has no right-left or bottom-top mode, and showing those titles
 * as LeftRight/UpDown would hand each eye the other eye's view and invert every depth cue. They
 * are shown in 2D from the first half of the frame (the right-eye view) instead.
 */
fun stereoModeFor(format: StereoFormat, eyeOrder: EyeOrder = EyeOrder.LEFT_RIGHT): StereoMode = when (format) {
    StereoFormat.HALF_SIDE_BY_SIDE, StereoFormat.FULL_SIDE_BY_SIDE ->
        if (swapsEyes(format, eyeOrder)) StereoMode.MonoLeft else StereoMode.LeftRight
    StereoFormat.HALF_OVER_UNDER, StereoFormat.FULL_OVER_UNDER ->
        if (swapsEyes(format, eyeOrder)) StereoMode.MonoUp else StereoMode.UpDown
    // Mono, MVC, MV-HEVC, and unspecified 3D have no packed panel mode here.
    else -> StereoMode.None
}

/** JNI entry points into `rust/theatre-core-jni` (`libtheatre_core.so`). */
internal object NativeStereo3D {
    init {
        val explicitPath = System.getProperty("meta.theatre.native.lib")
        if (!explicitPath.isNullOrBlank()) {
            loadHostLibrary(explicitPath)
        } else {
            System.loadLibrary("theatre_core")
        }
    }

    private fun loadHostLibrary(path: String) {
        try {
            System.load(path)
        } catch (err: UnsatisfiedLinkError) {
            if (err.message?.contains("already loaded in another classloader") != true) throw err
            // Robolectric sandboxes load classes in separate ClassLoaders within one JVM;
            // each ClassLoader requires its own native library path.
            val source = java.io.File(path)
            val ext = source.extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
            val copy = java.io.File.createTempFile("theatre_core_", ext)
            copy.deleteOnExit()
            source.copyTo(copy, overwrite = true)
            System.load(copy.absolutePath)
        }
    }

    @JvmStatic
    external fun nativeJellyfinStereoFormat(value: String?): Int

    @JvmStatic
    external fun nativeDetectStereo(
        video3dFormat: String?,
        path: String?,
        streamLabels: Array<String>,
    ): Int
}
