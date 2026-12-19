package com.example.hook

import android.appwidget.AppWidgetHostView
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.Space
import android.widget.TextView
import androidx.annotation.RequiresApi
import com.example.data.BlurConfig
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Applies individual blurred-wallpaper frosted backdrops behind each visible widget tile inside
 * ComplicationContainer (keyguard_complication_container) using a zero-child Drawable background.
 *
 * Adding zero child views and avoiding setOnHierarchyChangeListener preserves
 * ComplicationContainer's child indices and internal listeners without hooking unverified
 * complication/c or ComplicationWidgetPluginController classes.
 */
internal class ComplicationBackdropController(
    private val wallpaperProvider: WallpaperBlurProvider,
) {
    private var containerRef: WeakReference<ViewGroup>? = null
    private var hostContextRef: WeakReference<Context>? = null
    private var drawableRef: WeakReference<BackdropDrawable>? = null
    private var preDrawAttachedTo: WeakReference<ViewTreeObserver>? = null

    private var config: BlurConfig = BlurConfig()
    private var isAodOrHiddenState: Boolean = false
    private var isDozing: Boolean = false
    private var isStatusViewVisible: Boolean = true
    private var isControllerHidden: Boolean = false
    private var isBlurReduced: Boolean = false
    private var isWhiteWallpaper: Boolean = false
    private var darkAmount: Float = 0f

    private var lastWinX: Int = Int.MIN_VALUE
    private var lastWinY: Int = Int.MIN_VALUE
    private var lastHierarchySignature: Int = 0
    private var isSyncing: Boolean = false

    private val winLoc = IntArray(2)
    private val scratchRect = RectF()
    private val unionRect = RectF()
    private val scratchOutline = Outline()
    private val candidatesBuffer = ArrayList<TileCandidate>(MAX_TILES)
    private val tilesBuffer = ArrayList<TileRect>(MAX_TILES)
    private val loggedFirstTiles = AtomicBoolean(false)

    private data class TileCandidate(
        val rect: RectF,
        val hasOwnSurface: Boolean,
        val nativeCornerRadiusPx: Float? = null,
    )

    private data class TileRect(
        val rect: RectF,
        val cornerRadiusPx: Float,
        val hasOwnSurface: Boolean,
    )

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (!isSyncing) {
            sync(requestWallpaperIfMissing = false)
        }
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (v is ViewGroup) {
                attach(v)
            }
        }

        override fun onViewDetachedFromWindow(v: View) {
            if (containerRef?.get() === v) {
                detachPreDraw()
            }
        }
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        try {
            if (!isSyncing) {
                val container = containerRef?.get()
                if (container != null &&
                    container.isAttachedToWindow &&
                    container.isShown &&
                    container.width > 0 &&
                    container.height > 0 &&
                    !shouldHideNow(container)
                ) {
                    val signature = computeHierarchySignature(container)
                    if (signature != lastHierarchySignature) {
                        lastHierarchySignature = signature
                        sync(requestWallpaperIfMissing = false)
                    } else {
                        val drawable = drawableRef?.get()
                        if (drawable != null && drawable.isVisibleToDraw) {
                            container.getLocationInWindow(winLoc)
                            if (winLoc[0] != lastWinX || winLoc[1] != lastWinY) {
                                lastWinX = winLoc[0]
                                lastWinY = winLoc[1]
                                container.invalidate()
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Never disrupt SystemUI rendering.
        }
        true
    }

    fun setHostContext(context: Context) {
        hostContextRef = WeakReference(context)
    }

    fun updateConfig(newConfig: BlurConfig) {
        config = newConfig
        sync(requestWallpaperIfMissing = true)
    }

    fun updateDarkAmount(amount: Float) {
        val wasAod = darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        val nowAod = amount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
        darkAmount = amount
        if (wasAod != nowAod) {
            sync(requestWallpaperIfMissing = !nowAod)
        }
    }

    fun updateDozing(dozing: Boolean) {
        if (isDozing != dozing) {
            isDozing = dozing
            sync(requestWallpaperIfMissing = !dozing)
        }
    }

    fun updatePageState(aodOrHidden: Boolean) {
        if (isAodOrHiddenState != aodOrHidden) {
            isAodOrHiddenState = aodOrHidden
            sync(requestWallpaperIfMissing = !aodOrHidden)
        }
    }

    fun updateStatusViewVisible(visible: Boolean) {
        if (isStatusViewVisible != visible) {
            isStatusViewVisible = visible
            sync(requestWallpaperIfMissing = visible)
        }
    }

    fun updateControllerHidden(hidden: Boolean) {
        if (isControllerHidden != hidden) {
            isControllerHidden = hidden
            sync(requestWallpaperIfMissing = !hidden)
        }
    }

    fun updateWhiteWallpaper(whiteWallpaper: Boolean) {
        if (isWhiteWallpaper != whiteWallpaper) {
            isWhiteWallpaper = whiteWallpaper
            sync(requestWallpaperIfMissing = false)
        }
    }

    fun updateBlurReduced(reduced: Boolean) {
        if (isBlurReduced != reduced) {
            isBlurReduced = reduced
            sync(requestWallpaperIfMissing = !reduced)
        }
    }

    fun attach(container: ViewGroup) {
        val previous = containerRef?.get()
        if (previous !== container) {
            previous?.removeOnLayoutChangeListener(layoutListener)
            previous?.removeOnAttachStateChangeListener(attachListener)
            clearDrawableFrom(previous)
            drawableRef?.get()?.release()
            drawableRef = null
            detachPreDraw()

            containerRef = WeakReference(container)
            container.addOnLayoutChangeListener(layoutListener)
            container.addOnAttachStateChangeListener(attachListener)
            lastWinX = Int.MIN_VALUE
            lastWinY = Int.MIN_VALUE
            lastHierarchySignature = 0
        }

        if (preDrawAttachedTo?.get()?.isAlive != true) {
            val vto = container.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(preDrawListener)
                preDrawAttachedTo = WeakReference(vto)
            }
        }

        sync(requestWallpaperIfMissing = true)
    }

    fun detach() {
        val container = containerRef?.get()
        container?.removeOnLayoutChangeListener(layoutListener)
        container?.removeOnAttachStateChangeListener(attachListener)
        clearDrawableFrom(container)
        detachPreDraw()
        drawableRef?.get()?.release()
        drawableRef = null
        containerRef = null
        lastWinX = Int.MIN_VALUE
        lastWinY = Int.MIN_VALUE
        lastHierarchySignature = 0
    }

    private fun detachPreDraw() {
        val vto = preDrawAttachedTo?.get()
        if (vto != null && vto.isAlive) {
            vto.removeOnPreDrawListener(preDrawListener)
        }
        preDrawAttachedTo = null
    }

    private fun clearDrawableFrom(container: ViewGroup?) {
        val drawable = drawableRef?.get() ?: return
        if (container != null && container.background === drawable) {
            container.background = null
        }
    }

    private fun isDisabledByUser(): Boolean {
        return !config.widgetBlurEnabled ||
            config.widgetBlurOpacity <= BackdropGeometry.MIN_VISIBLE_OPACITY
    }

    private fun shouldHideNow(container: ViewGroup): Boolean {
        return isDisabledByUser() ||
            isAodOrHiddenState ||
            isDozing ||
            !isStatusViewVisible ||
            isControllerHidden ||
            container.visibility != View.VISIBLE ||
            darkAmount > BackdropGeometry.AOD_DARK_AMOUNT_THRESHOLD
    }

    fun sync(requestWallpaperIfMissing: Boolean) {
        if (isSyncing) return
        val container = containerRef?.get() ?: return
        isSyncing = true
        try {
            if (isDisabledByUser()) {
                drawableRef?.get()?.setHidden()
                clearDrawableFrom(container)
                return
            }

            if (shouldHideNow(container)) {
                val drawable = drawableRef?.get()
                if (drawable != null && drawable.setHidden()) {
                    container.invalidate()
                }
                return
            }

            if (container.width <= 0 || container.height <= 0) {
                drawableRef?.get()?.setHidden()
                return
            }

            lastHierarchySignature = computeHierarchySignature(container)
            val density = container.resources.displayMetrics.density
            val ownDrawable = drawableRef?.get()
            collectWidgetTileRects(container, ownDrawable, density, tilesBuffer)

            if (tilesBuffer.isEmpty()) {
                val drawable = drawableRef?.get()
                if (drawable != null && drawable.setHidden()) {
                    container.invalidate()
                }
                return
            }

            if (loggedFirstTiles.compareAndSet(false, true)) {
                val summary = tilesBuffer.joinToString(separator = ", ") { t ->
                    "[${t.rect.left.roundToInt()},${t.rect.top.roundToInt()}-" +
                        "${t.rect.right.roundToInt()},${t.rect.bottom.roundToInt()} " +
                        "r=${t.cornerRadiusPx.roundToInt()} surf=${t.hasOwnSurface}]"
                }
                XposedBridge.log("LockBlur: Complication resolved ${tilesBuffer.size} tile(s): $summary")
            }

            val drawable = ensureDrawableAttached(container, density)
            val hostCtx = hostContextRef?.get() ?: container.context
            val (displayW, displayH) = BackdropGeometry.readDisplaySize(hostCtx)
            val snapshot = if (isBlurReduced) null else wallpaperProvider.getCached(displayW, displayH)

            val changed = drawable.updateState(
                newTiles = tilesBuffer,
                opacity = config.widgetBlurOpacity.coerceIn(0f, 1f),
                whiteWallpaper = isWhiteWallpaper,
                blurReduced = isBlurReduced,
                snapshot = snapshot,
                displayWidth = displayW,
                displayHeight = displayH,
            )
            if (changed) {
                container.getLocationInWindow(winLoc)
                lastWinX = winLoc[0]
                lastWinY = winLoc[1]
                container.invalidate()
            }

            if (snapshot == null && !isBlurReduced && requestWallpaperIfMissing && displayW > 0 && displayH > 0) {
                wallpaperProvider.loadAsync(hostCtx, displayW, displayH) { loaded ->
                    val current = containerRef?.get() ?: return@loadAsync
                    if (loaded != null && !isBlurReduced && !shouldHideNow(current)) {
                        sync(requestWallpaperIfMissing = false)
                    }
                }
            }
        } finally {
            isSyncing = false
        }
    }

    private fun ensureDrawableAttached(container: ViewGroup, density: Float): BackdropDrawable {
        val existing = drawableRef?.get()
        val drawable = existing ?: BackdropDrawable(
            containerRef = WeakReference(container),
            blurRadiusPx = BackdropGeometry.BLUR_RADIUS_DP * density,
            strokeWidthPx = max(1f, density),
        ).also { drawableRef = WeakReference(it) }

        if (container.background !== drawable) {
            container.background = drawable
        }
        return drawable
    }

    /**
     * Resolves individual widget tile rectangles inside [container] in 3 stages:
     *  1. Prefer visible [AppWidgetHostView] descendants (never split inside a single widget host).
     *  2. Otherwise descend through transparent wrapper ViewGroups, separating distinct widget
     *     slots while keeping a single widget's internal leaves together.
     *  3. Fall back to the visible content union if nothing matched, then normalize padding,
     *     deduplicate heavy overlaps, preserve gaps between adjacent tiles, and compute radii.
     */
    private fun collectWidgetTileRects(
        container: ViewGroup,
        ownDrawable: Drawable?,
        density: Float,
        outTiles: MutableList<TileRect>,
    ) {
        outTiles.clear()
        candidatesBuffer.clear()

        // Stage 1: AppWidgetHostView descendants.
        collectAppWidgetHosts(container, container, ownDrawable, candidatesBuffer, depth = 0)

        // Stage 2: Generic container descent for non-AppWidgetHostView complications.
        if (candidatesBuffer.isEmpty()) {
            collectNonHostTiles(container, container, ownDrawable, density, candidatesBuffer, depth = 0)
        }

        // Stage 3: Fallback to tight visible content union so no real widget disappears.
        if (candidatesBuffer.isEmpty()) {
            if (collectVisibleUnionInAncestor(container, container, ownDrawable, unionRect, scratchRect)) {
                candidatesBuffer.add(TileCandidate(RectF(unionRect), hasOwnSurface = false))
            }
        }

        if (candidatesBuffer.isEmpty()) return

        val maxW = container.width.toFloat()
        val maxH = container.height.toFloat()
        val minDim = BackdropGeometry.MIN_TARGET_DIM_DP * density
        val padH = PADDING_HORIZONTAL_DP * density
        val padV = PADDING_VERTICAL_DP * density
        val minGap = MIN_TILE_GAP_DP * density

        val normalized = ArrayList<TileCandidate>(candidatesBuffer.size)
        for (i in 0 until candidatesBuffer.size) {
            val candidate = candidatesBuffer[i]
            val r = candidate.rect
            val left = if (candidate.hasOwnSurface) max(0f, r.left) else max(0f, r.left - padH)
            val top = if (candidate.hasOwnSurface) max(0f, r.top) else max(0f, r.top - padV)
            val right = if (candidate.hasOwnSurface) min(maxW, r.right) else min(maxW, r.right + padH)
            val bottom = if (candidate.hasOwnSurface) min(maxH, r.bottom) else min(maxH, r.bottom + padV)
            if (right - left >= minDim && bottom - top >= minDim) {
                normalized.add(
                    TileCandidate(
                        rect = RectF(left, top, right, bottom),
                        hasOwnSurface = candidate.hasOwnSurface,
                        nativeCornerRadiusPx = candidate.nativeCornerRadiusPx,
                    ),
                )
            }
        }
        if (normalized.isEmpty()) return

        // Deduplicate heavily overlapping candidates; prefer surfaced rects, then larger area.
        normalized.sortWith(
            compareByDescending<TileCandidate> { it.hasOwnSurface }
                .thenByDescending { it.rect.width() * it.rect.height() },
        )
        val deduped = ArrayList<TileCandidate>(normalized.size)
        for (i in 0 until normalized.size) {
            val cand = normalized[i]
            var shadowed = false
            for (j in 0 until deduped.size) {
                if (overlapRatio(cand.rect, deduped[j].rect) > OVERLAP_DEDUP_RATIO) {
                    shadowed = true
                    break
                }
            }
            if (!shadowed) {
                deduped.add(cand)
            }
        }

        // Stable reading-order sort (row bucket then left).
        val rowBucket = max(1f, 24f * density)
        deduped.sortWith(
            compareBy<TileCandidate> { (it.rect.centerY() / rowBucket).toInt() }
                .thenBy { it.rect.left },
        )

        // Trim overlapping or over-tight padded edges between adjacent tiles.
        for (i in 0 until deduped.size) {
            val a = deduped[i]
            for (j in i + 1 until deduped.size) {
                val b = deduped[j]
                trimAdjacentPair(a, b, minGap, minDim)
            }
        }

        val count = min(deduped.size, MAX_TILES)
        for (i in 0 until count) {
            val cand = deduped[i]
            val rect = cand.rect
            if (rect.width() >= minDim && rect.height() >= minDim) {
                val maxRadius = min(rect.width(), rect.height()) * 0.5f
                val radius = cand.nativeCornerRadiusPx?.coerceIn(0f, maxRadius)
                    ?: BackdropGeometry.computeTileCornerRadius(rect.width(), rect.height(), density)
                outTiles.add(TileRect(rect, radius, cand.hasOwnSurface))
            }
        }
    }

    private fun collectAppWidgetHosts(
        container: ViewGroup,
        current: ViewGroup,
        ownDrawable: Drawable?,
        out: MutableList<TileCandidate>,
        depth: Int,
    ) {
        if (depth >= MAX_DEPTH || out.size >= MAX_CANDIDATES) return
        for (i in 0 until current.childCount) {
            val child = current.getChildAt(i)
            if (!isViewVisible(child)) continue
            if (child is AppWidgetHostView) {
                if (hasVisibleContent(child, ownDrawable)) {
                    emitTileForSubtree(container, child, ownDrawable, out)
                }
            } else if (child is ViewGroup) {
                collectAppWidgetHosts(container, child, ownDrawable, out, depth + 1)
            }
        }
    }

    private fun collectNonHostTiles(
        container: ViewGroup,
        current: ViewGroup,
        ownDrawable: Drawable?,
        density: Float,
        out: MutableList<TileCandidate>,
        depth: Int,
    ) {
        if (depth >= MAX_DEPTH || out.size >= MAX_CANDIDATES || !isViewVisible(current)) return

        val isCurrentSurfaced = current !== container &&
            (hasVisibleBackground(current, ownDrawable) || current.clipToOutline)
        if (isCurrentSurfaced && current.width < container.width * 0.92f) {
            if (hasVisibleContent(current, ownDrawable) &&
                BackdropGeometry.mapDescendantBounds(container, current, scratchRect)
            ) {
                out.add(
                    TileCandidate(
                        rect = RectF(scratchRect),
                        hasOwnSurface = true,
                        nativeCornerRadiusPx = resolveNativeCornerRadius(current, ownDrawable),
                    ),
                )
            }
            return
        }

        val visibleChildren = ArrayList<View>(current.childCount)
        for (i in 0 until current.childCount) {
            val child = current.getChildAt(i)
            if (isViewVisible(child) && hasVisibleContent(child, ownDrawable)) {
                visibleChildren.add(child)
            }
        }

        if (visibleChildren.isEmpty()) {
            if (isCurrentSurfaced && BackdropGeometry.mapDescendantBounds(container, current, scratchRect)) {
                out.add(
                    TileCandidate(
                        rect = RectF(scratchRect),
                        hasOwnSurface = true,
                        nativeCornerRadiusPx = resolveNativeCornerRadius(current, ownDrawable),
                    ),
                )
            }
            return
        }

        if (visibleChildren.size == 1) {
            val only = visibleChildren[0]
            if (only is ViewGroup && !isCurrentSurfaced) {
                collectNonHostTiles(container, only, ownDrawable, density, out, depth + 1)
            } else if (isCurrentSurfaced && BackdropGeometry.mapDescendantBounds(container, current, scratchRect)) {
                out.add(
                    TileCandidate(
                        rect = RectF(scratchRect),
                        hasOwnSurface = true,
                        nativeCornerRadiusPx = resolveNativeCornerRadius(current, ownDrawable),
                    ),
                )
            } else if (BackdropGeometry.mapDescendantBounds(container, only, scratchRect)) {
                val ownSurf = hasVisibleBackground(only, ownDrawable)
                out.add(
                    TileCandidate(
                        rect = RectF(scratchRect),
                        hasOwnSurface = ownSurf,
                        nativeCornerRadiusPx = if (ownSurf) resolveNativeCornerRadius(only, ownDrawable) else null,
                    ),
                )
            }
            return
        }

        if (shouldSplitChildren(container, current, visibleChildren, ownDrawable, density)) {
            for (i in 0 until visibleChildren.size) {
                if (out.size >= MAX_CANDIDATES) break
                val child = visibleChildren[i]
                if (child is ViewGroup) {
                    val childSurfaced = hasVisibleBackground(child, ownDrawable) || child.clipToOutline
                    val isWideTransparentWrapper = !childSurfaced && child.width >= container.width * 0.85f
                    if (isWideTransparentWrapper || (!childSurfaced && canContainMultipleSlots(container, child, ownDrawable, density))) {
                        collectNonHostTiles(container, child, ownDrawable, density, out, depth + 1)
                    } else {
                        emitTileForSubtree(container, child, ownDrawable, out)
                    }
                } else if (BackdropGeometry.mapDescendantBounds(container, child, scratchRect)) {
                    out.add(TileCandidate(RectF(scratchRect), hasOwnSurface = hasVisibleBackground(child, ownDrawable)))
                }
            }
        } else {
            if (isCurrentSurfaced && BackdropGeometry.mapDescendantBounds(container, current, scratchRect)) {
                out.add(TileCandidate(RectF(scratchRect), hasOwnSurface = true))
            } else if (collectVisibleUnionInAncestor(container, current, ownDrawable, unionRect, scratchRect)) {
                out.add(TileCandidate(RectF(unionRect), hasOwnSurface = false))
            }
        }
    }

    private fun canContainMultipleSlots(
        container: ViewGroup,
        group: ViewGroup,
        ownDrawable: Drawable?,
        density: Float,
    ): Boolean {
        val visible = ArrayList<View>(group.childCount)
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (isViewVisible(c) && hasVisibleContent(c, ownDrawable)) {
                visible.add(c)
            }
        }
        return visible.size >= 2 && shouldSplitChildren(container, group, visible, ownDrawable, density)
    }

    private fun shouldSplitChildren(
        container: ViewGroup,
        parent: ViewGroup,
        visibleChildren: List<View>,
        ownDrawable: Drawable?,
        density: Float,
    ): Boolean {
        if (visibleChildren.size < 2) return false
        if (isMultiItemLayoutContainer(parent)) return true

        val parentSurfaced = parent !== container &&
            (hasVisibleBackground(parent, ownDrawable) || parent.clipToOutline)
        val minSlotDim = MIN_SLOT_DIM_DP * density
        val minSlotGap = MIN_SLOT_GAP_DP * density

        var surfacedSlots = 0
        val effectiveBounds = ArrayList<RectF>(visibleChildren.size)

        for (i in 0 until visibleChildren.size) {
            val child = visibleChildren[i]
            val childSurface = if (hasVisibleBackground(child, ownDrawable) || child.clipToOutline) {
                child
            } else if (child is ViewGroup) {
                findInnerSurface(child, ownDrawable)
            } else {
                null
            }
            if (childSurface != null &&
                childSurface.width >= minSlotDim &&
                childSurface.height >= minSlotDim
            ) {
                surfacedSlots += 1
            }
            if (child is ViewGroup) {
                val rect = RectF()
                val mapped = if (childSurface != null) {
                    BackdropGeometry.mapDescendantBounds(container, childSurface, rect)
                } else {
                    collectVisibleUnionInAncestor(container, child, ownDrawable, rect, scratchRect)
                }
                if (mapped && rect.width() >= minSlotDim && rect.height() >= minSlotDim) {
                    effectiveBounds.add(rect)
                }
            }
        }

        if (surfacedSlots >= 2) return true
        if (parentSurfaced) return false
        if (effectiveBounds.size < 2) return false

        // Split borderless ViewGroup siblings only when they are cleanly separated without overlap.
        var hasSeparatedPair = false
        for (i in 0 until effectiveBounds.size) {
            for (j in i + 1 until effectiveBounds.size) {
                val a = effectiveBounds[i]
                val b = effectiveBounds[j]
                if (overlapRatio(a, b) > 0.15f) return false
                val hGap = max(b.left - a.right, a.left - b.right)
                val vGap = max(b.top - a.bottom, a.top - b.bottom)
                if (hGap >= minSlotGap || vGap >= minSlotGap) {
                    hasSeparatedPair = true
                }
            }
        }
        return hasSeparatedPair
    }

    private fun isMultiItemLayoutContainer(group: ViewGroup): Boolean {
        val simpleName = group.javaClass.simpleName
        return simpleName.contains("RecyclerView", ignoreCase = false) ||
            simpleName.contains("GridLayout", ignoreCase = false) ||
            simpleName.contains("FlexboxLayout", ignoreCase = false)
    }

    private fun emitTileForSubtree(
        container: ViewGroup,
        root: ViewGroup,
        ownDrawable: Drawable?,
        out: MutableList<TileCandidate>,
    ) {
        val innerSurface = findInnerSurface(root, ownDrawable)
        if (innerSurface != null && BackdropGeometry.mapDescendantBounds(container, innerSurface, scratchRect)) {
            val nativeRadius = resolveNativeCornerRadius(innerSurface, ownDrawable)
                ?: resolveNativeCornerRadius(root, ownDrawable)
            out.add(TileCandidate(RectF(scratchRect), hasOwnSurface = true, nativeCornerRadiusPx = nativeRadius))
            return
        }
        if ((hasVisibleBackground(root, ownDrawable) || root.clipToOutline) &&
            BackdropGeometry.mapDescendantBounds(container, root, scratchRect)
        ) {
            val nativeRadius = resolveNativeCornerRadius(root, ownDrawable)
            out.add(TileCandidate(RectF(scratchRect), hasOwnSurface = true, nativeCornerRadiusPx = nativeRadius))
            return
        }
        val fallbackRadius = resolveNativeCornerRadius(root, ownDrawable)
            ?: (0 until root.childCount)
                .asSequence()
                .map { root.getChildAt(it) }
                .filter { isViewVisible(it) }
                .mapNotNull { resolveNativeCornerRadius(it, ownDrawable) }
                .firstOrNull()
        if (collectVisibleUnionInAncestor(container, root, ownDrawable, unionRect, scratchRect)) {
            out.add(TileCandidate(RectF(unionRect), hasOwnSurface = false, nativeCornerRadiusPx = fallbackRadius))
            return
        }
        if (BackdropGeometry.mapDescendantBounds(container, root, scratchRect)) {
            scratchRect.set(
                scratchRect.left + root.paddingLeft,
                scratchRect.top + root.paddingTop,
                scratchRect.right - root.paddingRight,
                scratchRect.bottom - root.paddingBottom,
            )
            if (!scratchRect.isEmpty) {
                out.add(TileCandidate(RectF(scratchRect), hasOwnSurface = false, nativeCornerRadiusPx = fallbackRadius))
            }
        }
    }

    private fun resolveNativeCornerRadius(view: View, ownDrawable: Drawable?): Float? {
        val provider = view.outlineProvider
        if (provider != null && view.width > 0 && view.height > 0) {
            runCatching {
                scratchOutline.setEmpty()
                provider.getOutline(view, scratchOutline)
                val r = scratchOutline.radius
                if (!r.isNaN() && !r.isInfinite() && r > 1f) {
                    return r
                }
            }
        }
        val bg = view.background
        if (bg != null && bg !== ownDrawable) {
            return extractDrawableCornerRadius(bg, depth = 0)
        }
        return null
    }

    private fun extractDrawableCornerRadius(drawable: Drawable?, depth: Int): Float? {
        if (drawable == null || depth >= 4) return null
        when (drawable) {
            is GradientDrawable -> {
                val r = drawable.cornerRadius
                if (!r.isNaN() && !r.isInfinite() && r > 1f) return r
                val radii = runCatching { drawable.cornerRadii }.getOrNull()
                val first = radii?.firstOrNull { !it.isNaN() && !it.isInfinite() && it > 1f }
                if (first != null) return first
            }
            is DrawableWrapper -> {
                return extractDrawableCornerRadius(drawable.drawable, depth + 1)
            }
            is LayerDrawable -> {
                val isRipple = drawable is RippleDrawable
                for (i in 0 until drawable.numberOfLayers) {
                    if (isRipple && drawable.getId(i) == android.R.id.mask) continue
                    val found = extractDrawableCornerRadius(drawable.getDrawable(i), depth + 1)
                    if (found != null) return found
                }
                if (isRipple) {
                    for (i in 0 until drawable.numberOfLayers) {
                        if (drawable.getId(i) == android.R.id.mask) {
                            val found = extractDrawableCornerRadius(drawable.getDrawable(i), depth + 1)
                            if (found != null) return found
                        }
                    }
                }
            }
            is DrawableContainer -> {
                val current = drawable.current
                if (current !== drawable) {
                    return extractDrawableCornerRadius(current, depth + 1)
                }
            }
        }
        return null
    }

    /**
     * Walks up to 3 levels into a widget subtree looking for the card's own surface view
     * (background drawable or clipToOutline) covering at least half of [root]'s width and height.
     */
    private fun findInnerSurface(root: ViewGroup, ownDrawable: Drawable?): View? {
        val minW = root.width * 0.5f
        val minH = root.height * 0.5f
        if (minW <= 0f || minH <= 0f) return null

        var current: ViewGroup = root
        for (level in 0 until 3) {
            var visibleCount = 0
            var singleVisible: View? = null
            var fullBgChild: View? = null
            for (i in 0 until current.childCount) {
                val child = current.getChildAt(i)
                if (!isViewVisible(child)) continue
                visibleCount += 1
                if (visibleCount == 1) {
                    singleVisible = child
                }
                if (fullBgChild == null &&
                    (hasVisibleBackground(child, ownDrawable) || child.clipToOutline) &&
                    child.width >= current.width * 0.8f &&
                    child.height >= current.height * 0.8f &&
                    child.width >= minW &&
                    child.height >= minH
                ) {
                    fullBgChild = child
                }
            }
            if (visibleCount == 1 && singleVisible != null) {
                if ((hasVisibleBackground(singleVisible, ownDrawable) || singleVisible.clipToOutline) &&
                    singleVisible.width >= minW &&
                    singleVisible.height >= minH
                ) {
                    return singleVisible
                }
                if (singleVisible is ViewGroup) {
                    current = singleVisible
                    continue
                }
                return null
            }
            return fullBgChild
        }
        return null
    }

    private fun collectVisibleUnionInAncestor(
        ancestor: ViewGroup,
        subtreeRoot: ViewGroup,
        ownDrawable: Drawable?,
        outUnion: RectF,
        scratch: RectF,
    ): Boolean {
        outUnion.setEmpty()
        var found = false
        for (i in 0 until subtreeRoot.childCount) {
            val child = subtreeRoot.getChildAt(i)
            if (walkVisibleInAncestor(ancestor, child, ownDrawable, outUnion, scratch, depth = 0)) {
                found = true
            }
        }
        return found && !outUnion.isEmpty
    }

    private fun walkVisibleInAncestor(
        ancestor: ViewGroup,
        view: View,
        ownDrawable: Drawable?,
        outUnion: RectF,
        scratch: RectF,
        depth: Int,
    ): Boolean {
        if (depth >= MAX_DEPTH || !isViewVisible(view)) return false
        if (view is ViewGroup) {
            var found = false
            if (hasVisibleBackground(view, ownDrawable) && view.width < ancestor.width * 0.92f) {
                if (BackdropGeometry.mapDescendantBounds(ancestor, view, scratch)) {
                    outUnion.union(scratch)
                    found = true
                }
            }
            for (i in 0 until view.childCount) {
                if (walkVisibleInAncestor(ancestor, view.getChildAt(i), ownDrawable, outUnion, scratch, depth + 1)) {
                    found = true
                }
            }
            return found
        }
        if (isBlankLeaf(view, ownDrawable)) return false
        if (BackdropGeometry.mapDescendantBounds(ancestor, view, scratch)) {
            outUnion.union(scratch)
            return true
        }
        return false
    }

    private fun hasVisibleContent(view: View, ownDrawable: Drawable?, depth: Int = 0): Boolean {
        if (depth >= MAX_DEPTH || !isViewVisible(view)) return false
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasVisibleContent(view.getChildAt(i), ownDrawable, depth + 1)) {
                    return true
                }
            }
            return depth > 0 && hasVisibleBackground(view, ownDrawable)
        }
        return !isBlankLeaf(view, ownDrawable)
    }

    private fun isViewVisible(view: View): Boolean {
        return view.visibility == View.VISIBLE &&
            view.width > 0 &&
            view.height > 0 &&
            view.alpha > 0.01f
    }

    private fun hasVisibleBackground(view: View, ownDrawable: Drawable?): Boolean {
        val bg = view.background ?: return false
        if (bg === ownDrawable) return false
        if (bg is ColorDrawable && Color.alpha(bg.color) == 0) return false
        return true
    }

    private fun isBlankLeaf(view: View, ownDrawable: Drawable?): Boolean {
        if (view is Space) return true
        if (hasVisibleBackground(view, ownDrawable)) return false
        if (view is TextView) {
            return view.text.isNullOrEmpty() &&
                view.compoundDrawablesRelative.all { it == null } &&
                view.compoundDrawables.all { it == null }
        }
        if (view is ImageView) {
            return view.drawable == null
        }
        return view.javaClass == View::class.java
    }

    private fun overlapRatio(a: RectF, b: RectF): Float {
        val interW = min(a.right, b.right) - max(a.left, b.left)
        val interH = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (interW <= 0f || interH <= 0f) return 0f
        val minArea = min(a.width() * a.height(), b.width() * b.height())
        if (minArea <= 0f) return 0f
        return (interW * interH) / minArea
    }

    private fun trimAdjacentPair(a: TileCandidate, b: TileCandidate, minGap: Float, minDim: Float) {
        val ra = a.rect
        val rb = b.rect
        val vOverlap = min(ra.bottom, rb.bottom) - max(ra.top, rb.top)
        val hOverlap = min(ra.right, rb.right) - max(ra.left, rb.left)

        if (vOverlap > 0.4f * min(ra.height(), rb.height())) {
            val leftCand = if (ra.centerX() <= rb.centerX()) a else b
            val rightCand = if (ra.centerX() <= rb.centerX()) b else a
            val gap = rightCand.rect.left - leftCand.rect.right
            val shouldTrim = gap < 0f || (gap < minGap && (!leftCand.hasOwnSurface || !rightCand.hasOwnSurface))
            if (shouldTrim) {
                val needed = minGap - gap
                when {
                    !leftCand.hasOwnSurface && rightCand.hasOwnSurface && gap >= 0f -> {
                        val nextRight = leftCand.rect.right - needed
                        if (nextRight - leftCand.rect.left >= minDim) leftCand.rect.right = nextRight
                    }
                    leftCand.hasOwnSurface && !rightCand.hasOwnSurface && gap >= 0f -> {
                        val nextLeft = rightCand.rect.left + needed
                        if (rightCand.rect.right - nextLeft >= minDim) rightCand.rect.left = nextLeft
                    }
                    else -> {
                        val mid = (leftCand.rect.right + rightCand.rect.left) * 0.5f
                        val nextRight = mid - minGap * 0.5f
                        val nextLeft = mid + minGap * 0.5f
                        if (nextRight - leftCand.rect.left >= minDim && rightCand.rect.right - nextLeft >= minDim) {
                            leftCand.rect.right = nextRight
                            rightCand.rect.left = nextLeft
                        }
                    }
                }
            }
        } else if (hOverlap > 0.4f * min(ra.width(), rb.width())) {
            val topCand = if (ra.centerY() <= rb.centerY()) a else b
            val bottomCand = if (ra.centerY() <= rb.centerY()) b else a
            val gap = bottomCand.rect.top - topCand.rect.bottom
            val shouldTrim = gap < 0f || (gap < minGap && (!topCand.hasOwnSurface || !bottomCand.hasOwnSurface))
            if (shouldTrim) {
                val needed = minGap - gap
                when {
                    !topCand.hasOwnSurface && bottomCand.hasOwnSurface && gap >= 0f -> {
                        val nextBottom = topCand.rect.bottom - needed
                        if (nextBottom - topCand.rect.top >= minDim) topCand.rect.bottom = nextBottom
                    }
                    topCand.hasOwnSurface && !bottomCand.hasOwnSurface && gap >= 0f -> {
                        val nextTop = bottomCand.rect.top + needed
                        if (bottomCand.rect.bottom - nextTop >= minDim) bottomCand.rect.top = nextTop
                    }
                    else -> {
                        val mid = (topCand.rect.bottom + bottomCand.rect.top) * 0.5f
                        val nextBottom = mid - minGap * 0.5f
                        val nextTop = mid + minGap * 0.5f
                        if (nextBottom - topCand.rect.top >= minDim && bottomCand.rect.bottom - nextTop >= minDim) {
                            topCand.rect.bottom = nextBottom
                            bottomCand.rect.top = nextTop
                        }
                    }
                }
            }
        }
    }

    /** Allocation-free lightweight hash of container & upper widget hierarchy for pre-draw tracking. */
    private fun computeHierarchySignature(group: ViewGroup, depth: Int = 0): Int {
        var hash = group.childCount * 31 + group.width * 7 + group.height * 13
        if (depth >= 4) return hash
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            hash = hash * 31 + child.visibility
            hash = hash * 31 + child.left
            hash = hash * 31 + child.top
            hash = hash * 31 + child.right
            hash = hash * 31 + child.bottom
            hash = hash * 31 + (if (child.alpha > 0.01f) 1 else 0)
            if (child is ViewGroup && child !is AppWidgetHostView) {
                hash = hash * 31 + computeHierarchySignature(child, depth + 1)
            } else if (child is AppWidgetHostView) {
                hash = hash * 31 + child.childCount
            }
        }
        return hash
    }

    private class BackdropDrawable(
        private val containerRef: WeakReference<ViewGroup>,
        private val blurRadiusPx: Float,
        strokeWidthPx: Float,
    ) : Drawable() {

        var isVisibleToDraw: Boolean = false
            private set

        private val tiles = ArrayList<TileRect>(4)
        private var opacity: Float = 0f
        private var whiteWallpaper: Boolean = false
        private var blurReduced: Boolean = false
        private var snapshot: WallpaperBlurProvider.WallpaperSnapshot? = null
        private var displayWidth: Int = 0
        private var displayHeight: Int = 0

        private val winLoc = IntArray(2)
        private val matrix = Matrix()
        private val glassPainter = BackdropGeometry.GlassRoundRectPainter(strokeWidthPx)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        private var renderNodeHelpers: MutableList<Any>? = null

        fun setHidden(): Boolean {
            if (!isVisibleToDraw) return false
            isVisibleToDraw = false
            clearRenderNodeEffects()
            return true
        }

        fun updateState(
            newTiles: List<TileRect>,
            opacity: Float,
            whiteWallpaper: Boolean,
            blurReduced: Boolean,
            snapshot: WallpaperBlurProvider.WallpaperSnapshot?,
            displayWidth: Int,
            displayHeight: Int,
        ): Boolean {
            val tilesChanged = haveTilesChanged(newTiles)
            val changed = !isVisibleToDraw ||
                tilesChanged ||
                abs(this.opacity - opacity) > 0.005f ||
                this.whiteWallpaper != whiteWallpaper ||
                this.blurReduced != blurReduced ||
                this.snapshot?.bitmap !== snapshot?.bitmap ||
                this.snapshot?.isPreBlurred != snapshot?.isPreBlurred ||
                this.displayWidth != displayWidth ||
                this.displayHeight != displayHeight

            if ((blurReduced && !this.blurReduced) ||
                (snapshot?.isPreBlurred == true && this.snapshot?.isPreBlurred != true)
            ) {
                clearRenderNodeEffects()
            }

            isVisibleToDraw = true
            if (tilesChanged) {
                tiles.clear()
                for (i in 0 until newTiles.size) {
                    val t = newTiles[i]
                    tiles.add(TileRect(RectF(t.rect), t.cornerRadiusPx, t.hasOwnSurface))
                }
            }
            this.opacity = opacity
            this.whiteWallpaper = whiteWallpaper
            this.blurReduced = blurReduced
            this.snapshot = snapshot
            this.displayWidth = displayWidth
            this.displayHeight = displayHeight
            return changed
        }

        private fun haveTilesChanged(newTiles: List<TileRect>): Boolean {
            if (tiles.size != newTiles.size) return true
            for (i in 0 until tiles.size) {
                val a = tiles[i]
                val b = newTiles[i]
                if (abs(a.rect.left - b.rect.left) > 1f ||
                    abs(a.rect.top - b.rect.top) > 1f ||
                    abs(a.rect.right - b.rect.right) > 1f ||
                    abs(a.rect.bottom - b.rect.bottom) > 1f ||
                    abs(a.cornerRadiusPx - b.cornerRadiusPx) > 1f ||
                    a.hasOwnSurface != b.hasOwnSurface
                ) {
                    return true
                }
            }
            return false
        }

        private fun clearRenderNodeEffects() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val helpers = renderNodeHelpers ?: return
            for (i in 0 until helpers.size) {
                (helpers[i] as? RenderNodeBlurHelper)?.clearEffect()
            }
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun obtainRenderNodeHelper(index: Int): RenderNodeBlurHelper {
            val helpers = renderNodeHelpers ?: ArrayList<Any>(MAX_TILES).also { renderNodeHelpers = it }
            while (helpers.size <= index) {
                helpers.add(RenderNodeBlurHelper(blurRadiusPx, "LockBlurComplication_${helpers.size}"))
            }
            return helpers[index] as RenderNodeBlurHelper
        }

        fun release() {
            isVisibleToDraw = false
            snapshot = null
            tiles.clear()
            glassPainter.release()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val helpers = renderNodeHelpers
                if (helpers != null) {
                    for (i in 0 until helpers.size) {
                        (helpers[i] as? RenderNodeBlurHelper)?.release()
                    }
                    helpers.clear()
                }
                renderNodeHelpers = null
            }
        }

        override fun draw(canvas: Canvas) {
            if (!isVisibleToDraw || tiles.isEmpty() || opacity <= BackdropGeometry.MIN_VISIBLE_OPACITY) {
                return
            }
            val snap = snapshot
            val bmp = snap?.bitmap?.takeIf { !it.isRecycled }
            val container = containerRef.get()
            if (!blurReduced && bmp != null && container != null) {
                container.getLocationInWindow(winLoc)
                val refW = snap.displayWidth.takeIf { it > 0 } ?: displayWidth
                val refH = snap.displayHeight.takeIf { it > 0 } ?: displayHeight
                val tint = BackdropGeometry.TINT_LIGHT_WALLPAPER_BLUR
                val stroke = BackdropGeometry.STROKE_LIGHT_WALLPAPER

                if (snap.isPreBlurred) {
                    if (BackdropGeometry.computeCenterCropMatrix(
                            bmp.width,
                            bmp.height,
                            refW,
                            refH,
                            winLoc[0].toFloat(),
                            winLoc[1].toFloat(),
                            matrix,
                        )
                    ) {
                        for (i in 0 until tiles.size) {
                            val tile = tiles[i]
                            glassPainter.draw(
                                canvas = canvas,
                                rect = tile.rect,
                                cornerRadiusPx = tile.cornerRadiusPx,
                                blurredBitmap = bmp,
                                shaderMatrix = matrix,
                                tintColor = tint,
                                strokeColor = if (tile.hasOwnSurface) Color.TRANSPARENT else stroke,
                                tintOpacity = opacity,
                                visibilityAlpha = 1f,
                            )
                        }
                        return
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canvas.isHardwareAccelerated) {
                    val scaledTint = BackdropGeometry.scaleColorAlpha(tint, opacity)
                    var drewAny = false
                    for (i in 0 until tiles.size) {
                        val tile = tiles[i]
                        val pillWinX = winLoc[0] + tile.rect.left
                        val pillWinY = winLoc[1] + tile.rect.top
                        if (BackdropGeometry.computeCenterCropMatrix(
                                bmp.width,
                                bmp.height,
                                refW,
                                refH,
                                pillWinX,
                                pillWinY,
                                matrix,
                            )
                        ) {
                            val helper = obtainRenderNodeHelper(i)
                            helper.draw(
                                canvas = canvas,
                                left = tile.rect.left,
                                top = tile.rect.top,
                                width = tile.rect.width().roundToInt(),
                                height = tile.rect.height().roundToInt(),
                                cornerRadiusPx = tile.cornerRadiusPx,
                                bitmap = bmp,
                                matrix = matrix,
                                paint = bitmapPaint,
                                tintColor = scaledTint,
                                alpha = 1f,
                            )
                            drewAny = true
                        }
                    }
                    if (drewAny) return
                }
            }

            // Fallback frosted translucent rounded pills when wallpaper or blur is unavailable.
            val fill = BackdropGeometry.TINT_LIGHT_WALLPAPER_FALLBACK
            val stroke = BackdropGeometry.STROKE_LIGHT_WALLPAPER
            fillPaint.color = BackdropGeometry.scaleColorAlpha(fill, opacity)
            strokePaint.color = BackdropGeometry.scaleColorAlpha(stroke, opacity)
            for (i in 0 until tiles.size) {
                val tile = tiles[i]
                canvas.drawRoundRect(tile.rect, tile.cornerRadiusPx, tile.cornerRadiusPx, fillPaint)
                if (!tile.hasOwnSurface) {
                    canvas.drawRoundRect(tile.rect, tile.cornerRadiusPx, tile.cornerRadiusPx, strokePaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class RenderNodeBlurHelper(
        private val blurRadiusPx: Float,
        nodeName: String,
    ) {
        private val node = RenderNode(nodeName)
        private val outline = Outline()
        private var hasEffect = false
        private var lastW = -1
        private var lastH = -1
        private var lastRadius = -1f

        fun draw(
            canvas: Canvas,
            left: Float,
            top: Float,
            width: Int,
            height: Int,
            cornerRadiusPx: Float,
            bitmap: Bitmap,
            matrix: Matrix,
            paint: Paint,
            tintColor: Int,
            alpha: Float,
        ) {
            if (width <= 0 || height <= 0) return
            if (width != lastW || height != lastH || abs(cornerRadiusPx - lastRadius) > 0.5f) {
                lastW = width
                lastH = height
                lastRadius = cornerRadiusPx
                node.setPosition(0, 0, width, height)
                outline.setRoundRect(0, 0, width, height, cornerRadiusPx)
                outline.alpha = 1f
                node.setOutline(outline)
                node.setClipToOutline(true)
                node.setClipToBounds(true)
            }
            if (!hasEffect) {
                node.setRenderEffect(
                    RenderEffect.createBlurEffect(blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP),
                )
                hasEffect = true
            }
            node.alpha = alpha.coerceIn(0f, 1f)

            val recording = node.beginRecording(width, height)
            try {
                recording.drawBitmap(bitmap, matrix, paint)
                recording.drawColor(tintColor)
            } finally {
                node.endRecording()
            }

            canvas.save()
            canvas.translate(left, top)
            canvas.drawRenderNode(node)
            canvas.restore()
        }

        fun clearEffect() {
            if (hasEffect) {
                node.setRenderEffect(null)
                hasEffect = false
            }
        }

        fun release() {
            clearEffect()
            node.discardDisplayList()
        }
    }

    companion object {
        private const val MAX_DEPTH = 14
        private const val MAX_TILES = 8
        private const val MAX_CANDIDATES = 16
        private const val PADDING_HORIZONTAL_DP = 5f
        private const val PADDING_VERTICAL_DP = 4f
        private const val MIN_TILE_GAP_DP = 4f
        private const val MIN_SLOT_DIM_DP = 40f
        private const val MIN_SLOT_GAP_DP = 6f
        private const val OVERLAP_DEDUP_RATIO = 0.55f
    }
}
