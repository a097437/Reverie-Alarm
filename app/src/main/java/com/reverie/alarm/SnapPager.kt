package com.reverie.alarm

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ============================================================================
// 左右分頁的手感（月曆換月、底部 5 大分頁、週／日視圖共用）：
//   - 拖曳中 1:1 跟手（HorizontalPager 負責），隨時可以反方向拖回來
//   - 放開的那一刻就決定要去哪一頁，並立刻回報（不等畫面停穩）
//   - 吸附用「不過頭的彈簧」，接續手指放開時的速度；吸附途中再按住可以直接接手
// ============================================================================

/** 慢慢放開時，拖過這個比例（頁寬）就換頁 */
const val SNAP_THRESHOLD = 0.35f
/** 放開時比這個速度快就算「甩」，不看距離 */
private val SNAP_FLING_VELOCITY = 320.dp
private const val SNAP_STIFFNESS = 500f
/** 動畫從放手前一幀接起（120Hz 一幀約 8ms）：不然放手後第一幀會停在原地，看起來頓一下 */
private const val SNAP_LEAD_NANOS = 8_000_000L

/**
 * 放開手指時要停在哪一頁。頁碼很大時（週／日視圖約 10000）小數精度不夠，呼叫端傳的是相對位置（goal = 0）。
 * @param goal 原本停著（或正要去）的頁
 * @param origin 這次拖曳從哪個位置開始；停著的時候開始拖＝[goal]，吸附途中被接手＝接手當下的位置
 * @param position 放開時的位置（頁，可以是小數）
 * @param fling 甩的方向：1 往後、-1 往前、0 沒有甩
 */
fun snapTarget(goal: Int, origin: Float, position: Float, fling: Int): Int {
    val caught = abs(origin - goal) > 0.02f
    return when {
        fling > 0 -> {
            val next = ceil(position).toInt()
            // 整趟往後拖再往後甩 → 到下一頁（連續快滑時以正要去的那頁起算）；往前拖、又往後甩回 → 回到原本
            if (position >= origin) maxOf(goal + 1, next).coerceAtMost(next + 1) else next
        }
        fling < 0 -> {
            val prev = floor(position).toInt()
            if (position <= origin) minOf(goal - 1, prev).coerceAtLeast(prev - 1) else prev
        }
        caught -> position.roundToInt()
        else -> {
            val moved = position - goal
            val pages = if (abs(moved) >= SNAP_THRESHOLD) floor(abs(moved) - SNAP_THRESHOLD).toInt() + 1 else 0
            if (moved >= 0f) goal + pages else goal - pages
        }
    }
}

/** 彈簧不會衝過頭的最大起始速度（臨界阻尼：超過「角頻率 × 距離」才會衝過目標） */
fun snapVelocity(velocity: Float, distance: Float, stiffness: Float): Float {
    val limit = sqrt(stiffness) * abs(distance)
    return if (velocity * distance <= 0f) velocity else velocity.coerceIn(-limit, limit)
}

/**
 * 分頁器的狀態：[pager] 給 HorizontalPager，[fling] 決定放開後的動作。
 * @param slideWithin [goTo] 離這麼多頁以內用滑的，更遠就直接跳
 */
class SnapPagerController(
    val pager: PagerState,
    density: Density,
    private val slideMs: Int,
    private val slideWithin: Int,
    private val report: (Int) -> Unit
) {
    /** 停著、或正要去的頁（不是 Compose 狀態：改變時不用重組） */
    private var goal = pager.currentPage
    /** 動畫途中被打斷時，離 [goal] 幾頁；沒有就是 null */
    private var caughtAt: Float? = null
    /** [goTo] 的動畫還沒走完（被打斷的那一瞬間也算，因為它的例外可能比 fling 晚到） */
    private var sliding = false
    /** 上次決定要去哪一頁之後，手指有沒有拖過 */
    private var dragged = false
    private val minFling = with(density) { SNAP_FLING_VELOCITY.toPx() }

    /** 目前位置離 [page] 幾頁（先減再加小數，大頁碼也不會失準） */
    private fun offsetFrom(page: Int): Float = (pager.currentPage - page) + pager.currentPageOffsetFraction

    private fun setGoal(page: Int) {
        if (page == goal) return
        goal = page
        report(page)
    }

    val fling = object : TargetedFlingBehavior {
        override suspend fun ScrollScope.performFling(
            initialVelocity: Float,
            onRemainingDistanceUpdated: (Float) -> Unit
        ): Float {
            val pagePx = (pager.layoutInfo.pageSize + pager.layoutInfo.pageSpacing).toFloat()
            if (pagePx <= 0f) return initialVelocity
            val base = goal
            val direction = if (abs(initialVelocity) < minFling) 0 else if (initialVelocity > 0f) 1 else -1
            val caught = caughtAt ?: if (sliding) offsetFrom(base) else null
            sliding = false
            // 頁面裡的清單慣性捲完時，也會對外層分頁送一次速度 0 的「放手」。
            // 手指沒有拖分頁、只是動畫被它打斷 → 繼續去原本要去的頁，不要被拉回來
            val notByFinger = caught != null && !dragged && direction == 0
            val step = if (notByFinger) 0 else snapTarget(0, caught ?: 0f, offsetFrom(base), direction)
            val target = (base + step).coerceIn(0, (pager.pageCount - 1).coerceAtLeast(0))
            caughtAt = null
            dragged = false
            setGoal(target)

            val distance = -offsetFrom(target) * pagePx
            // 已經對齊（例如在第一頁往回甩、最後一頁往後甩）：不用動，否則彈簧會帶著速度來回晃一下
            if (abs(distance) < 0.5f) return 0f
            try {
                var last = 0f
                AnimationState(
                    initialValue = 0f,
                    initialVelocity = snapVelocity(initialVelocity, distance, SNAP_STIFFNESS),
                    lastFrameTimeNanos = System.nanoTime() - SNAP_LEAD_NANOS
                ).animateTo(
                    distance,
                    spring(Spring.DampingRatioNoBouncy, SNAP_STIFFNESS, visibilityThreshold = 1f),
                    sequentialAnimation = true
                ) {
                    scrollBy(value - last)
                    last = value
                    onRemainingDistanceUpdated(distance - value)
                }
                // 補上四捨五入的零頭，剛好對齊
                val rest = -offsetFrom(target) * pagePx
                if (abs(rest) > 0.01f) scrollBy(rest)
            } catch (e: CancellationException) {
                caughtAt = offsetFrom(goal)
                throw e
            }
            return 0f
        }
    }

    /** 不是用手滑的（箭頭、底部分頁、搜尋…）：滑過去；太遠就直接跳 */
    suspend fun goTo(page: Int) {
        if (page == goal) return
        goal = page
        sliding = true
        try {
            if (abs(page - pager.currentPage) <= slideWithin) {
                pager.animateScrollToPage(page, animationSpec = tween(slideMs, easing = Motion.EnterEasing))
            } else {
                pager.scrollToPage(page)
            }
            sliding = false
            caughtAt = null
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // 畫面關了：照常結束
            // 只是被接手：記住位置，放開時由 fling 決定
            if (sliding) {
                sliding = false
                caughtAt = offsetFrom(goal)
            }
        }
    }

    /** 記下手指開始拖分頁 */
    suspend fun watchDrag() {
        pager.interactionSource.interactions.collect { if (it is DragInteraction.Start) dragged = true }
    }

    /** 不是由手指放開觸發的換頁（例如無障礙操作）停穩後，也要回報 */
    suspend fun followSettledPage() {
        snapshotFlow { pager.settledPage }.collectLatest { page ->
            delay(120) // 吸附被接手的瞬間會短暫算「停住」，等一下再看
            if (!pager.isScrollInProgress && pager.settledPage == page) {
                caughtAt = null
                setGoal(page)
            }
        }
    }
}

/**
 * @param page 外部要顯示的頁；只在協程裡讀，換頁時呼叫端不用重組
 * @param onPage 手指放開決定換頁的那一刻回報
 */
@Composable
fun rememberSnapPager(
    pageCount: Int,
    page: () -> Int,
    slideMs: Int,
    slideWithin: Int,
    onPage: (Int) -> Unit
): SnapPagerController {
    val pager = rememberPagerState(initialPage = Snapshot.withoutReadObservation { page() }) { pageCount }
    val density = LocalDensity.current
    val latestPage by rememberUpdatedState(page)
    val latestOnPage by rememberUpdatedState(onPage)
    val controller = remember(pager, density) { SnapPagerController(pager, density, slideMs, slideWithin) { latestOnPage(it) } }
    LaunchedEffect(controller) { snapshotFlow { latestPage() }.collectLatest { controller.goTo(it) } }
    LaunchedEffect(controller) { controller.followSettledPage() }
    LaunchedEffect(controller) { controller.watchDrag() }
    return controller
}
