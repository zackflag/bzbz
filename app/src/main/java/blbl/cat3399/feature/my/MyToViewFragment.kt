package blbl.cat3399.feature.my

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import blbl.cat3399.R
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.ui.DpadGridController
import blbl.cat3399.core.ui.FocusTreeUtils
import blbl.cat3399.core.ui.popup.AppPopup
import blbl.cat3399.core.ui.postIfAlive
import blbl.cat3399.core.ui.requestFocusAdapterPositionReliable
import blbl.cat3399.core.ui.requestFocusFirstItemOrSelfAfterRefresh
import blbl.cat3399.databinding.FragmentMyToviewBinding
import blbl.cat3399.feature.following.openUpDetailFromVideoCard
import blbl.cat3399.feature.player.PlayerActivity
import blbl.cat3399.feature.video.VideoCardActionController
import blbl.cat3399.feature.video.VideoCardAdapter
import blbl.cat3399.feature.video.VideoCardDismissBehavior
import blbl.cat3399.feature.video.VideoCardVisibilityFilter
import blbl.cat3399.feature.video.buildVideoCardPlaylistToken
import blbl.cat3399.feature.video.openVideoDetailFromCards
import blbl.cat3399.feature.video.removeVideoCardAndRestoreFocus
import blbl.cat3399.ui.RefreshKeyHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class ToViewFilter(val label: String) {
    ALL("全部"),
    UNWATCHED("未看"),
    UNFINISHED("未看完"),
    ;

    fun apply(cards: List<VideoCard>): List<VideoCard> =
        when (this) {
            ALL -> cards
            UNWATCHED -> cards.filter { !it.progressFinished && (it.progressSec == null || it.progressSec <= 0L) }
            UNFINISHED -> cards.filter { !it.progressFinished }
        }

    companion object {
        fun watchedCount(cards: List<VideoCard>): Int = cards.count { it.progressFinished }
    }
}

class MyToViewFragment : Fragment(), MyTabSwitchFocusTarget, RefreshKeyHandler {
    private var _binding: FragmentMyToviewBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: VideoCardAdapter
    private var actionController: VideoCardActionController? = null
    private var initialLoadTriggered: Boolean = false
    private var requestToken: Int = 0
    private var pendingFocusFirstItemFromTabSwitch: Boolean = false
    private var pendingFocusFirstItemAfterRefresh: Boolean = false
    private var dpadGridController: DpadGridController? = null
    private var allVisibleItems: List<VideoCard> = emptyList()
    private var activeFilter: ToViewFilter = ToViewFilter.ALL
    private var clearingWatched: Boolean = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMyToviewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        if (!::adapter.isInitialized) {
            val controller =
                VideoCardActionController(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    dismissBehavior = VideoCardDismissBehavior.DeleteToView,
                    onOpenDetail = { _, pos -> openDetail(pos) },
                    onOpenUp = { card -> openUpDetailFromVideoCard(card) },
                    onCardRemoved = { stableKey ->
                        allVisibleItems = allVisibleItems.filterNot { it.stableKey() == stableKey }
                        updateToolbarUi()
                        val recycler = _binding?.recycler
                        recycler?.removeVideoCardAndRestoreFocus(
                            adapter = adapter,
                            stableKey = stableKey,
                            isAlive = { _binding != null && isResumed },
                        )
                        if (adapter.itemCount <= 0) {
                            _binding?.let { activeFilterButton().requestFocus() }
                        }
                    },
                )
            actionController = controller
            adapter =
                VideoCardAdapter(
                    onClick = { card, pos ->
                        val cards = adapter.snapshot()
                        if (BiliClient.prefs.playerOpenDetailBeforePlay) {
                            requireContext().openVideoDetailFromCards(
                                cards = cards,
                                position = pos,
                                source = "MyToView",
                            )
                        } else {
                            val token =
                                cards.buildVideoCardPlaylistToken(
                                    index = pos,
                                    source = "MyToView",
                                ) ?: return@VideoCardAdapter
                            startActivity(
                                Intent(requireContext(), PlayerActivity::class.java)
                                    .putExtra(PlayerActivity.EXTRA_BVID, card.bvid)
                                    .putExtra(PlayerActivity.EXTRA_CID, card.cid ?: -1L)
                                    .apply {
                                        card.progressSec?.takeIf { it >= 5L }?.let { sec ->
                                            putExtra(PlayerActivity.EXTRA_START_POSITION_MS, sec * 1000L)
                                        }
                                    }
                                    .putExtra(PlayerActivity.EXTRA_PLAYLIST_TOKEN, token)
                                    .putExtra(PlayerActivity.EXTRA_PLAYLIST_INDEX, pos),
                            )
                        }
                    },
                    onLongClick = { card, _ ->
                        openUpDetailFromVideoCard(card)
                        true
                    },
                    actionDelegate = controller,
                )
        } else {
            actionController?.updateScope(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
            )
        }
        setupToolbar()
        binding.recycler.adapter = adapter
        binding.recycler.setHasFixedSize(true)
        binding.recycler.layoutManager = GridLayoutManager(requireContext(), spanCountForWidth(resources))
        (binding.recycler.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        dpadGridController?.release()
        dpadGridController =
            DpadGridController(
                recyclerView = binding.recycler,
                callbacks =
                    object : DpadGridController.Callbacks {
                        override fun onTopEdge(): Boolean {
                            val target = activeFilterButton()
                            if (target.requestFocus()) return true
                            focusSelectedMyTabIfAvailable()
                            return true
                        }

                        override fun onLeftEdge(): Boolean {
                            return switchToPrevMyTabFromContentEdge()
                        }

                        override fun onRightEdge() {
                            switchToNextMyTabFromContentEdge()
                        }

                        override fun canLoadMore(): Boolean = false

                        override fun loadMore() = Unit
                    },
                config =
                    DpadGridController.Config(
                        isEnabled = { _binding != null && isResumed },
                        enableCenterLongPressToLongClick = true,
                    ),
            ).also { it.install() }
        binding.swipeRefresh.setOnRefreshListener {
            pendingFocusFirstItemAfterRefresh = true
            dpadGridController?.parkFocusForDataSetReset()
            reload()
        }
    }

    private fun setupToolbar() {
        val toolbarButtons =
            listOf(
                binding.btnFilterAll,
                binding.btnFilterUnwatched,
                binding.btnFilterUnfinished,
                binding.btnClearWatched,
            )
        val keyListener =
            View.OnKeyListener { v, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        focusSelectedMyTabIfAvailable()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (adapter.itemCount > 0) {
                            binding.recycler.requestFocusAdapterPositionReliable(
                                position = 0,
                                smoothScroll = false,
                                isAlive = { _binding != null && isResumed },
                                onFocused = {},
                            )
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (v === binding.btnFilterAll) {
                            switchToPrevMyTabFromContentEdge()
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (v === binding.btnClearWatched) {
                            switchToNextMyTabFromContentEdge()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
        toolbarButtons.forEach { it.setOnKeyListener(keyListener) }

        binding.btnFilterAll.setOnClickListener { selectFilter(ToViewFilter.ALL) }
        binding.btnFilterUnwatched.setOnClickListener { selectFilter(ToViewFilter.UNWATCHED) }
        binding.btnFilterUnfinished.setOnClickListener { selectFilter(ToViewFilter.UNFINISHED) }
        binding.btnClearWatched.setOnClickListener { confirmAndClearWatched() }
        updateToolbarUi()
    }

    private fun activeFilterButton(): TextView =
        when (activeFilter) {
            ToViewFilter.ALL -> binding.btnFilterAll
            ToViewFilter.UNWATCHED -> binding.btnFilterUnwatched
            ToViewFilter.UNFINISHED -> binding.btnFilterUnfinished
        }

    private fun selectFilter(filter: ToViewFilter) {
        if (activeFilter == filter) return
        activeFilter = filter
        updateToolbarUi()
        adapter.submit(activeFilter.apply(allVisibleItems))
        _binding?.recycler?.scrollToPosition(0)
    }

    private fun updateToolbarUi() {
        val b = _binding ?: return
        val allCount = allVisibleItems.size
        val unwatchedCount = ToViewFilter.UNWATCHED.apply(allVisibleItems).size
        val unfinishedCount = ToViewFilter.UNFINISHED.apply(allVisibleItems).size
        val watchedCount = ToViewFilter.watchedCount(allVisibleItems)

        fun styleButton(btn: TextView, label: String, selected: Boolean) {
            btn.text = if (selected) "✓ $label" else label
            btn.alpha = if (selected) 1.0f else 0.78f
        }

        styleButton(b.btnFilterAll, "全部($allCount)", activeFilter == ToViewFilter.ALL)
        styleButton(b.btnFilterUnwatched, "未看($unwatchedCount)", activeFilter == ToViewFilter.UNWATCHED)
        styleButton(b.btnFilterUnfinished, "未看完($unfinishedCount)", activeFilter == ToViewFilter.UNFINISHED)
        b.btnClearWatched.text = if (watchedCount > 0) "清除已看完($watchedCount)" else "清除已看完"
        b.btnClearWatched.alpha = if (watchedCount > 0) 1.0f else 0.65f
    }

    private fun confirmAndClearWatched() {
        if (clearingWatched) return
        val ctx = context ?: return
        val watchedCount = ToViewFilter.watchedCount(allVisibleItems)
        if (watchedCount <= 0) {
            AppToast.show(ctx, "当前没有已看完的稍后再看视频")
            return
        }
        AppPopup.confirm(
            context = ctx,
            title = "清除已看完",
            message = "确定清除全部 $watchedCount 个已看完的稍后再看视频吗？",
            positiveText = "清除",
            negativeText = "取消",
            onPositive = { executeClearWatched() },
        )
    }

    private fun executeClearWatched() {
        if (clearingWatched) return
        clearingWatched = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                BiliApi.toViewClearWatched()
                context?.let { AppToast.show(it, "已清除已看完的视频") }
                _binding?.swipeRefresh?.isRefreshing = true
                reload()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("MyToView", "clear watched failed", t)
                context?.let { AppToast.show(it, "清除失败：${t.message ?: "请重试"}") }
            } finally {
                clearingWatched = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (binding.recycler.layoutManager as? GridLayoutManager)?.spanCount = spanCountForWidth(resources)
        maybeTriggerInitialLoad()
        silentRefreshForProgressDataSource()
        maybeConsumePendingFocusFirstItemFromTabSwitch()
    }

    override fun handleRefreshKey(): Boolean {
        val b = _binding ?: return false
        if (!isResumed) return false
        if (b.swipeRefresh.isRefreshing) return true
        b.swipeRefresh.isRefreshing = true
        pendingFocusFirstItemAfterRefresh = true
        dpadGridController?.parkFocusForDataSetReset()
        reload()
        return true
    }

    override fun requestFocusFirstItemFromTabSwitch(): Boolean {
        pendingFocusFirstItemFromTabSwitch = true
        if (!isResumed) return true
        return maybeConsumePendingFocusFirstItemFromTabSwitch()
    }

    private fun maybeConsumePendingFocusFirstItemFromTabSwitch(): Boolean {
        if (!pendingFocusFirstItemFromTabSwitch) return false
        if (!isAdded || _binding == null) return false
        if (!isResumed) return false
        if (!this::adapter.isInitialized) return false

        val focused = activity?.currentFocus
        if (focused != null &&
            (FocusTreeUtils.isDescendantOf(focused, binding.toviewToolbar) ||
                (focused != binding.recycler && FocusTreeUtils.isDescendantOf(focused, binding.recycler)))
        ) {
            pendingFocusFirstItemFromTabSwitch = false
            return false
        }

        if (adapter.itemCount <= 0) {
            activeFilterButton().requestFocus()
            pendingFocusFirstItemFromTabSwitch = false
            return true
        }

        val recycler = binding.recycler
        recycler.postIfAlive(isAlive = { _binding != null }) {
            val vh = recycler.findViewHolderForAdapterPosition(0)
            if (vh != null) {
                vh.itemView.requestFocus()
                pendingFocusFirstItemFromTabSwitch = false
                return@postIfAlive
            }
            recycler.scrollToPosition(0)
            recycler.postIfAlive(isAlive = { _binding != null }) {
                recycler.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() ?: recycler.requestFocus()
                pendingFocusFirstItemFromTabSwitch = false
            }
        }
        return true
    }

    private fun maybeTriggerInitialLoad() {
        if (initialLoadTriggered) return
        if (!this::adapter.isInitialized) return
        if (adapter.itemCount != 0) {
            initialLoadTriggered = true
            return
        }
        if (binding.swipeRefresh.isRefreshing) return
        binding.swipeRefresh.isRefreshing = true
        reload()
        initialLoadTriggered = true
    }

    private fun silentRefreshForProgressDataSource() {
        val b = _binding ?: return
        if (!initialLoadTriggered) return
        if (allVisibleItems.isEmpty()) return
        if (b.swipeRefresh.isRefreshing) return
        reload()
    }

    private fun reload() {
        val token = ++requestToken
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val list = BiliApi.toViewList()
                if (token != requestToken) return@launch
                val focusedBefore = activity?.currentFocus
                val recyclerBefore = _binding?.recycler
                val wasFocusedInRecycler =
                    focusedBefore != null &&
                        recyclerBefore != null &&
                        (focusedBefore === recyclerBefore || FocusTreeUtils.isDescendantOf(focusedBefore, recyclerBefore))
                val focusedPosBefore =
                    if (wasFocusedInRecycler && focusedBefore != null && recyclerBefore != null) {
                        recyclerBefore.findContainingViewHolder(focusedBefore)?.bindingAdapterPosition
                            ?.takeIf { it >= 0 }
                    } else {
                        null
                    }
                if (pendingFocusFirstItemAfterRefresh) {
                    dpadGridController?.parkFocusForDataSetReset()
                }
                allVisibleItems = VideoCardVisibilityFilter.filterVisible(list)
                updateToolbarUi()
                adapter.submit(activeFilter.apply(allVisibleItems))
                _binding?.recycler?.postIfAlive(isAlive = { _binding != null }) {
                    val isUiAlive = { _binding != null && isResumed }
                    if (pendingFocusFirstItemAfterRefresh) {
                        pendingFocusFirstItemAfterRefresh = false
                        if (adapter.itemCount <= 0) {
                            activeFilterButton().requestFocus()
                        } else {
                            binding.recycler.requestFocusFirstItemOrSelfAfterRefresh(
                                itemCount = adapter.itemCount,
                                smoothScroll = false,
                                isAlive = isUiAlive,
                            )
                        }
                        return@postIfAlive
                    }
                    if (wasFocusedInRecycler) {
                        if (adapter.itemCount <= 0) {
                            activeFilterButton().requestFocus()
                        } else {
                            val targetPos = (focusedPosBefore ?: 0).coerceIn(0, adapter.itemCount - 1)
                            binding.recycler.requestFocusAdapterPositionReliable(
                                position = targetPos,
                                smoothScroll = false,
                                isAlive = isUiAlive,
                                onFocused = {},
                            )
                        }
                        return@postIfAlive
                    }
                    maybeConsumePendingFocusFirstItemFromTabSwitch()
                    dpadGridController?.consumePendingFocusAfterLoadMore()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.e("MyToView", "load failed", t)
                context?.let { AppToast.show(it, getString(R.string.error_load_retry)) }
            } finally {
                if (token == requestToken) _binding?.swipeRefresh?.isRefreshing = false
            }
        }
    }

    override fun onDestroyView() {
        initialLoadTriggered = false
        dpadGridController?.release()
        dpadGridController = null
        _binding?.recycler?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun openDetail(position: Int) {
        requireContext().openVideoDetailFromCards(
            cards = adapter.snapshot(),
            position = position,
            source = "MyToView",
        )
    }
}
