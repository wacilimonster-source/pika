package com.pika.ui.detail

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pika.core.download.DownloadManager
import com.pika.core.log.LogStore
import com.pika.core.model.ComicChapter
import com.pika.core.model.ComicComment
import com.pika.core.model.ComicDetail
import com.pika.core.model.ComicSummary
import com.pika.core.source.ComicRef
import com.pika.core.source.Source
import com.pika.core.source.SourceManager
import com.pika.core.source.SourceType
import com.pika.data.FavouriteSync
import com.pika.data.ReaderPrefs
import com.pika.data.UpdatedAtCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** 漫画详情 VM：基本信息 + 章节列表 + 相关推荐 + 评论区（当前源） */
class ComicDetailViewModel : ViewModel() {

    private val _comic = MutableStateFlow<ComicDetail?>(null)
    val comic: StateFlow<ComicDetail?> = _comic

    private val _chapters = MutableStateFlow<List<ComicChapter>>(emptyList())
    val chapters: StateFlow<List<ComicChapter>> = _chapters

    /** 章节列表加载失败原因（null = 无错误）。此前失败被静默吞掉，"开始阅读"永久禁用且无提示 */
    private val _chaptersError = MutableStateFlow<String?>(null)
    val chaptersError: StateFlow<String?> = _chaptersError

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    // ---- 相关推荐 ----
    private val _recommendations = MutableStateFlow<List<ComicSummary>>(emptyList())
    val recommendations: StateFlow<List<ComicSummary>> = _recommendations

    // ---- 评论区 ----
    private val _comments = MutableStateFlow<List<ComicComment>>(emptyList())
    val comments: StateFlow<List<ComicComment>> = _comments

    private val _commentLoading = MutableStateFlow(false)
    val commentLoading: StateFlow<Boolean> = _commentLoading

    private val _commentEndReached = MutableStateFlow(false)
    val commentEndReached: StateFlow<Boolean> = _commentEndReached

    private val _commentError = MutableStateFlow<String?>(null)
    val commentError: StateFlow<String?> = _commentError

    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending

    var commentPage: Int = 1
        private set

    // 楼中楼缓存：commentId -> 已加载子评论
    private val _subComments = MutableStateFlow<Map<String, List<ComicComment>>>(emptyMap())
    val subComments: StateFlow<Map<String, List<ComicComment>>> = _subComments

    private val _loadingSubIds = MutableStateFlow<Set<String>>(emptySet())
    val loadingSubIds: StateFlow<Set<String>> = _loadingSubIds

    private val _replyingTo = MutableStateFlow<String?>(null)
    val replyingTo: StateFlow<String?> = _replyingTo

    // ── 评论点赞（D2）──────────────────────────────────────────────────────

    /** 本会话内已赞的评论 id（服务端不回传已赞状态，UI 以此高亮） */
    private val _likedComments = MutableStateFlow<Set<String>>(emptySet())
    val likedComments: StateFlow<Set<String>> = _likedComments

    private val _likeError = MutableStateFlow<String?>(null)
    val likeError: StateFlow<String?> = _likeError

    /** 点赞/取消点赞：乐观更新（图标与计数立即变），失败回滚并提示 */
    fun toggleLike(comment: ComicComment) {
        val comicId = loadedComicId
        if (comicId.isEmpty()) return
        val liked = comment.id in _likedComments.value
        val delta = if (liked) -1 else 1
        applyLike(comment.id, delta)
        viewModelScope.launch {
            try {
                src().likeComment(comicId, comment.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                applyLike(comment.id, -delta)
                _likeError.value = "点赞失败：${e.message ?: "网络错误"}"
            }
        }
    }

    private fun applyLike(commentId: String, delta: Int) {
        // 展平查找全部子评论列表：只搜第一个列表会漏掉其余楼中楼（复测发现）
        val comment = _comments.value.firstOrNull { it.id == commentId }
            ?: _subComments.value.values.firstNotNullOfOrNull { list ->
                list.firstOrNull { it.id == commentId }
            }
            ?: return
        _likedComments.value = if (delta > 0) {
            _likedComments.value + commentId
        } else {
            _likedComments.value - commentId
        }
        val updated = comment.copy(likesCount = (comment.likesCount + delta).coerceAtLeast(0))
        _comments.value = _comments.value.map { if (it.id == commentId) updated else it }
        _subComments.value = _subComments.value.mapValues { (_, list) ->
            list.map { if (it.id == commentId) updated else it }
        }
    }

    fun consumeLikeError(): String? {
        val v = _likeError.value
        _likeError.value = null
        return v
    }

    var loadedComicId: String = ""
        private set

    /**
     * 本页固化使用的源：进入时由作品标识解析得出。
     *
     * 不能运行时读 `SourceManager.current()` —— 用户在详情页停留时切换数据源，
     * 之后重试/翻页/收藏就会拿另一个源去请求这本书。
     */
    var source: SourceType = SourceManager.activeSource.value
        private set

    private var loadedRef: String = ""

    private fun src(): Source = SourceManager.sourceOf(source)

    /** 加载代数：切换漫画时自增，旧协程回调前校验，防止脏数据覆盖新漫画状态 */
    private var loadGeneration = 0
    private var loadJob: kotlinx.coroutines.Job? = null

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    // S14-2：能力位必须是 Compose 状态——普通 var 变化不触发重组，评论不支持/
    // 收藏不支持时对应 UI（入口/按钮）的隐藏会滞后到下一次无关重组才生效
    var commentSupported: Boolean by mutableStateOf(true)
        private set

    /** 本地历史进度（上次阅读到第几话第几页），无则 null */
    private val _lastProgress = MutableStateFlow<ReaderPrefs.Progress?>(null)
    val lastProgress: StateFlow<ReaderPrefs.Progress?> = _lastProgress

    /**
     * 重新读取本地进度（S-5.4）：从阅读器返回详情时 ON_RESUME 触发。
     * 此前进度只在 load() 进入时读一次——阅读期间保存的进度在当前详情页
     * 永远不可见（仍显示「开始阅读」），用户会以为进度丢了。
     */
    fun refreshLastProgress() {
        val ref = loadedRef
        if (ref.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            _lastProgress.value = readLastProgress(ref)
        }
    }

    /**
     * 读取本地进度：失败一律视为无进度（进度读取不值得打扰用户），取消必须放行。
     * load()（进页）与 refreshLastProgress()（ON_RESUME 刷新）共用，避免两份实现漂移。
     */
    private suspend fun readLastProgress(ref: String): ReaderPrefs.Progress? =
        try {
            ReaderPrefs.current().lastProgressAsync(ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    fun load(ref: String) {
        if (loadedRef == ref && _comic.value != null) return
        val (src, comicId) = ComicRef.parse(ref)
        source = src
        loadedRef = ref
        loadedComicId = comicId
        // 取消上一本漫画还在跑的请求，避免旧结果覆盖新漫画状态
        loadJob?.cancel()
        loadJob = null
        val gen = ++loadGeneration
        _error.value = null
        _chaptersError.value = null
        // 切换漫画时清理评论区临时状态：楼中楼缓存/回复目标/加载中标记，
        // 否则旧楼数据残留内存，且回复框可能仍指向已不存在的旧评论
        _subComments.value = emptyMap()
        _loadingSubIds.value = emptySet()
        _replyingTo.value = null
        _commentEndReached.value = false
        _commentError.value = null
        // 必须复位：loadComments 用 _commentLoading 作重入锁，而它的收尾复位带 gen 守卫
        // （旧代不复位）。漏掉这一行的话，切书瞬间若旧评论请求在途，_commentLoading 会
        // 永久停在 true —— 之后所有漫画的评论区都卡在加载中，直到 VM 销毁。
        _commentLoading.value = false
        _comments.value = emptyList()
        _recommendations.value = emptyList()
        commentPage = 1
        // 读取本地历史进度（不阻塞主线程）
        viewModelScope.launch(Dispatchers.IO) {
            if (gen != loadGeneration) return@launch
            _lastProgress.value = readLastProgress(ref)
        }
        loadJob = viewModelScope.launch {
            val chaptersJob = launch {
                _loading.value = true
                try {
                    val list = src().chapters(comicId)
                    if (gen != loadGeneration) return@launch
                    _chapters.value = list
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 失败要可见：章节恒空会让"开始阅读/下载整本"永久禁用，用户毫无线索
                    if (gen == loadGeneration) {
                        _chaptersError.value = e.message?.takeIf { it.isNotBlank() } ?: "章节加载失败"
                    }
                } finally {
                    if (gen == loadGeneration) _loading.value = false
                }
            }
            try {
                val detail = src().comicDetail(comicId)
                if (gen != loadGeneration) return@launch
                // 用详情接口的真实收藏态初始化心形：此前 _favourited 恒以 false 起始，
                // 导致已收藏的作品显示为未收藏、首次点击语义相反（需点两次才能取消）
                _favourited.value = detail.isFavourite
                _comic.value = detail.also {
                    // 列表接口不返回更新时间，详情拉到就记录，供关注流回填展示
                    if (it.updatedAt.isNotBlank()) {
                        UpdatedAtCache.put(ref, it.updatedAt)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == loadGeneration) {
                    _error.value = e.message ?: "加载失败"
                }
            }
            chaptersJob.join()
        }
        loadRecommendations(comicId, gen)
        loadComments(comicId, page = 1, gen = gen)
        observeDownloaded(comicId)
    }

    /**
     * 相关推荐（官方接口 comics/{id}/recommendation，唯一数据源）。
     * 失败不再完全静默：写调试日志（此前接口 404/限流/返回空都直接吞掉，区块消失无任何线索）。
     */
    fun loadRecommendations(comicId: String, gen: Int = loadGeneration) {
        viewModelScope.launch {
            try {
                val list = src().recommendations(comicId)
                LogStore.log("Detail", "I", "recommendations: comic=$comicId, ${list.size} items")
                if (gen == loadGeneration) _recommendations.value = list
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.log("Detail", "E", "recommendations failed: comic=$comicId, error=${e.message}")
                if (gen == loadGeneration) _recommendations.value = emptyList()
            }
        }
    }

    /** 章节列表加载失败后的重试入口：只重拉章节，不动详情/评论/推荐 */
    fun retryChapters(comicId: String) {
        val gen = loadGeneration
        viewModelScope.launch {
            _chaptersError.value = null
            _loading.value = true
            try {
                val list = src().chapters(comicId)
                if (gen != loadGeneration) return@launch
                _chapters.value = list
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == loadGeneration) {
                    _chaptersError.value = e.message?.takeIf { it.isNotBlank() } ?: "章节加载失败"
                }
            } finally {
                if (gen == loadGeneration) _loading.value = false
            }
        }
    }

    /**
     * 已下载章节号集合（供 UI 查表）。
     *
     * 此前 UI 在 `remember { }` 里逐项同步调 isDownloaded → 内部 listFiles() 目录遍历，
     * 章节列表每个 item 组合时都做一次磁盘 IO，滚动与下载进度刷新都会卡顿。
     * 现改为「章节列表 / 下载任务任一变化时，在 IO 线程重算一次」。
     */
    private val _downloadedOrders = kotlinx.coroutines.flow.MutableStateFlow<Set<Int>>(emptySet())
    val downloadedOrders: kotlinx.coroutines.flow.StateFlow<Set<Int>> = _downloadedOrders

    private var downloadedJob: kotlinx.coroutines.Job? = null

    fun observeDownloaded(comicId: String) {
        downloadedJob?.cancel()
        downloadedJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.flow.combine(_chapters, DownloadManager.tasks) { chs, _ -> chs }
                .collectLatest { chs ->
                    val set = chs.asSequence()
                        .map { it.order }
                        .filter { DownloadManager.isDownloaded(comicId, it) }
                        .toSet()
                    _downloadedOrders.value = set
                }
        }
    }

    /** 下载指定章节（入队，由 DownloadManager 调度） */
    fun downloadChapter(comicId: String, comic: ComicDetail?, chapter: ComicChapter) {
        DownloadManager.enqueue(
            comicId = comicId,
            comicTitle = comic?.title ?: comicId,
            coverUrl = comic?.coverUrl ?: "",
            order = chapter.order,
            epTitle = chapter.title,
            // 单章页数运行时才可知，传 0 由 runTask 拉取真实页数后回填
            pageCount = 0,
            source = source.name,
        )
    }

    /** 下载整本漫画（跳过已下载章节） */
    fun downloadAll(comicId: String, comic: ComicDetail?, chapters: List<ComicChapter>) {
        DownloadManager.enqueueAll(
            comicId = comicId,
            comicTitle = comic?.title ?: comicId,
            coverUrl = comic?.coverUrl ?: "",
            chapters = chapters.map { it.order to it.title },
            source = source.name,
        )
    }

    // ── 收藏 ──────────────────────────────────────────────────────────────
    private var favouriteSupported: Boolean by mutableStateOf(true)
    private val _favourited = MutableStateFlow(false)
    val favourited: StateFlow<Boolean> = _favourited

    private val _favouriteError = MutableStateFlow<String?>(null)
    val favouriteError: StateFlow<String?> = _favouriteError

    /** 当前源是否支持收藏 */
    fun canFavourite(): Boolean = favouriteSupported

    /** 收藏 / 取消收藏（切换） */
    fun favourite() {
        val comicId = loadedComicId
        if (comicId.isEmpty()) return
        viewModelScope.launch {
            try {
                val now = src().favourite(comicId, !_favourited.value)
                // 以源返回的真实状态回写，避免切换型接口本地失步
                _favourited.value = now
                // 通知收藏列表页返回时刷新（此前取消收藏后列表残留、新收藏不可见）
                FavouriteSync.dirty = true
                LogStore.log("Detail", "I", "favourite toggled: comic=$comicId, favourited=$now")
            } catch (e: UnsupportedOperationException) {
                favouriteSupported = false
                LogStore.log("Detail", "I", "favourite not supported by current source")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "未知错误"
                _favouriteError.value = msg
                LogStore.log("Detail", "E", "favourite failed: comic=$comicId, error=$msg")
            }
        }
    }

    fun consumeFavouriteError(): String? {
        val v = _favouriteError.value
        _favouriteError.value = null
        return v
    }

    // ── 评论 ──────────────────────────────────────────────────────────────

    /** 评论加载序号：send()/新加载接管后，旧请求的收尾复位必须失效（否则重入锁被提前打开） */
    private var commentSeq = 0

    /** 分页加载评论（page=1 时重置；gen 用于防止旧漫画的评论写入新页面） */
    fun loadComments(comicId: String, page: Int, gen: Int = loadGeneration) {
        if (_commentLoading.value) return
        if (page > 1 && _commentEndReached.value) return
        // 重入锁必须在 launch 前同步置位：否则"加载更多"同帧双击会发出两个相同请求，
        // 追加后重复 key 触发 LazyColumn 崩溃
        _commentLoading.value = true
        _commentError.value = null
        val seq = ++commentSeq
        viewModelScope.launch {
            try {
                val result = src().comments(comicId, page)
                // seq 也必须匹配：send() 成功后已作废旧分页请求，在途旧响应不得再发布
                if (gen != loadGeneration || seq != commentSeq) return@launch
                // 追加前按 id 去重：分页漂移产生的重复评论会让 LazyColumn key 重复而闪退
                _comments.value = if (page == 1) result.items
                else (_comments.value + result.items).distinctBy { it.id }
                _commentEndReached.value = page >= result.pages
                commentPage = page
                // S15：以服务端回传的 isLiked 播种点赞基线（此前该字段从未消费，
                // 对已赞评论的首次点击会被当「点赞」发出，服务端实际切成取消赞）
                val liked = result.items.filter { it.isLiked }.map { it.id }
                _likedComments.value = if (page == 1) liked.toSet() else (_likedComments.value + liked).toSet()
            } catch (e: UnsupportedOperationException) {
                commentSupported = false
                _commentError.value = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == loadGeneration) _commentError.value = e.message ?: "评论加载失败"
            } finally {
                // 只有"仍是最新一次加载"才收尾复位：被 send() 接管的在途请求不得复位
                if (gen == loadGeneration && seq == commentSeq) _commentLoading.value = false
            }
        }
    }

    fun setReplyingTo(commentId: String?) {
        _replyingTo.value = commentId
    }

    /** 发表评论 / 回复 */
    fun send(content: String, onSent: (String?) -> Unit = {}) {
        if (_sending.value || content.isBlank()) return
        val comicId = loadedComicId
        val replyId = _replyingTo.value
        viewModelScope.launch {
            _sending.value = true
            try {
                if (replyId != null) {
                    src().replyComment(replyId, content.trim())
                } else {
                    src().sendComment(comicId, content.trim())
                }
                _replyingTo.value = null
                // 重新加载第一页（新评论置顶展示）。
                // 先作废在途评论分页（序号失效 + 解锁），否则在途请求回来要么被
                // 重入锁拦截（列表永久空白），要么覆盖成"只剩第 2 页"
                commentSeq++
                _commentLoading.value = false
                _comments.value = emptyList()
                loadComments(comicId, page = 1)
                onSent(null)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                onSent(e.message ?: "发送失败")
            } finally {
                _sending.value = false
            }
        }
    }

    /** 加载楼中楼子评论（第一页） */
    fun toggleSubComments(commentId: String) {
        val current = _subComments.value
        if (current.containsKey(commentId)) {
            // 已加载 → 收起
            _subComments.value = current - commentId
            return
        }
        _loadingSubIds.value = _loadingSubIds.value + commentId
        viewModelScope.launch {
            try {
                val result = src().commentChildren(commentId, page = 1)
                _subComments.value = _subComments.value + (commentId to result.items)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 加载子评论失败静默
            } finally {
                _loadingSubIds.value = _loadingSubIds.value - commentId
            }
        }
    }
}
