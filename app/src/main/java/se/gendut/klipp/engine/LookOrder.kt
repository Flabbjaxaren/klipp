package se.gendut.klipp.engine

/**
 * Where the preview applies the timeline's look (A15-F32). The export's order is the contract: each layer's own effects
 * (grade, key, mask), the composition (opacity, blend modes, transitions), then the look once over the composed
 * picture, then the matte, titles and captions (CompositionBuilder: the look after the compositor). A non-linear look on
 * each layer instead gives look(A)·(1−t) + look(B)·t where the export gives look(A·(1−t) + B·t) – wherever layers mix
 * (opacity, blend modes, dissolves, soft masks) the two differ, so it is never done.
 */
enum class LookPath {
    /** No look: nothing to order. */
    NONE,
    /** One layer (nothing stacked): the main player applies it – the same as after the composition. */
    MAIN,
    /** Android 13+ with the GPU path: one screen effect (RuntimeShader) over the whole stack; titles drawn outside it. */
    SCREEN,
    /**
     * Without the screen effect (Android 10–12, or the GPU path unsupported or broken): the main player applies the look
     * once, and the stacked parts are shown only from their pre-rendered composite – rendered without the look (see
     * RenderCache), so the main player's look goes over the composed picture. Until a part is rendered its upper layers are
     * left out there and the monitor says so; a render is keyed by everything in its picture, so a stale one is never
     * shown (the look itself is not in the files and may change freely).
     */
    RENDERED,
}

object LookOrder {
    /** The path the program monitor uses now (diagnostics: the bridge's film_test op=look). */
    @Volatile var shown: LookPath = LookPath.NONE

    fun path(sdk: Int, gpuSupported: Boolean, gpuBroken: Boolean, lookNeutral: Boolean, stacked: Boolean): LookPath = when {
        lookNeutral -> LookPath.NONE
        sdk >= 33 && gpuSupported && !gpuBroken -> if (stacked) LookPath.SCREEN else LookPath.MAIN
        else -> LookPath.RENDERED
    }

    /** [path] on this phone ([stacked]: some layer above the bottom one, or a dissolve, in the preview's plan). */
    fun current(lookNeutral: Boolean, stacked: Boolean): LookPath =
        path(android.os.Build.VERSION.SDK_INT, GpuGrade.supported, GpuGrade.broken, lookNeutral, stacked)

    /** The look an upper layer's player applies: never one of its own (see the class). */
    @Suppress("UNUSED_PARAMETER")
    fun layerLook(path: LookPath, look: Look): Look = Look.NONE

    /**
     * The edit point layer's (the bottom layer's next clip in a player of its own, covering the main player at a cut: the
     * same picture, so the same look as the main player's).
     */
    fun handoffLook(path: LookPath, look: Look): Look = if (path == LookPath.SCREEN) Look.NONE else look

    /** The main player's: the look once over what it plays (the bottom layer, or a pre-rendered composite). */
    fun playerLook(path: LookPath, look: Look): Look = if (path == LookPath.SCREEN) Look.NONE else look

    /** Upper layers only from their pre-rendered composite ([LookPath.RENDERED]). */
    fun stackOnlyRendered(path: LookPath): Boolean = path == LookPath.RENDERED

    /** Whether, with [look] (null: none), this phone shows stacked parts only rendered (the render's scheduling). */
    fun rendersStack(look: Look?): Boolean = stackOnlyRendered(current(lookNeutral = look?.isNeutral != false, stacked = true))

    /** Whether no look at all can bring this phone to [LookPath.RENDERED] (StackCover may then leave more out). */
    fun rendersNever(): Boolean = current(lookNeutral = false, stacked = true) != LookPath.RENDERED

    /** The program stack's test tag (and what the bridge reports). */
    fun tag(path: LookPath): String = when (path) {
        LookPath.SCREEN -> "wholeLook"
        LookPath.RENDERED -> "lookAfterLayers"
        else -> "programStack"
    }

    /** For the playback summary. */
    fun describe(path: LookPath): String = when (path) {
        LookPath.NONE -> "none"
        LookPath.MAIN -> "in the main player (one layer – as the export)"
        LookPath.SCREEN -> "on the whole picture (screen effect, as the export)"
        LookPath.RENDERED -> "once in the main player, after the layers: stacked parts only from their render (as the export; Android < 13 or no GPU path)"
    }
}
