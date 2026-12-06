package com.tailznic.player

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import coil.transform.CircleCropTransformation
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    companion object {
        const val SUPABASE_URL = "https://wrcvxauvcjiqhaclekpx.supabase.co"
        const val SUPABASE_KEY = "sb_publishable_HAN4e1i4a1Yq-_-o4fHlVg_NAXkLm-9"
        const val GH_USER = "Tailznic"
        const val GH_REPO = "tailznic.github.io"
        const val GH_FOLDER = "media"
        const val MAX_VIDEO_BYTES = 10L * 1024L * 1024L
        const val MAX_AVATAR_BYTES = 500L * 1024L
    }

    data class Profile(val id: String, val username: String, val avatarUrl: String)

    data class CommentItem(
        val id: String,
        val userId: String,
        val author: String,
        val text: String,
        val time: String,
        val parentId: String?,
        val replyToAuthor: String,
        var likes: Int = 0,
        var likedByMe: Boolean = false
    )

    data class FeedItem(
        val id: String,
        val targetId: String,
        var title: String,
        val tags: String,
        var author: String,
        val authorId: String,
        val createdAt: String?,
        val url: String,
        val source: String,
        var likes: Int = 0,
        var likedByMe: Boolean = false,
        val comments: MutableList<CommentItem> = mutableListOf()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val prefs by lazy { getSharedPreferences("tailznic_native_v1", Context.MODE_PRIVATE) }

    private var accessToken: String? = null
    private var currentUserId: String? = null
    private var currentUserEmail: String? = null
    private var currentProfile: Profile? = null

    private val profilesMap = mutableMapOf<String, Profile>()
    private val allItems = mutableListOf<FeedItem>()
    private val feedList = mutableListOf<FeedItem>()
    private val pendingNewItems = mutableListOf<FeedItem>()

    private var playbackSpeed = 1.0f
    private var startWithSound = true
    private var activePlayer: ExoPlayer? = null
    private var activePosition = -1
    private var manualPaused = false
    private var mutedByLeave = false

    private lateinit var viewPager: ViewPager2
    private lateinit var adapter: FeedAdapter
    private lateinit var chipAvatar: ImageView
    private lateinit var chipTitle: TextView
    private lateinit var chipAuthor: TextView
    private lateinit var newBannerBtn: TextView
    private lateinit var likeBtn: TextView
    private lateinit var likeCountTxt: TextView
    private lateinit var commentCountTxt: TextView
    private lateinit var progressBar: SeekBar

    private var pendingUploadVideoUri: Uri? = null
    private var uploadDialogFileLabel: TextView? = null
    private var pendingAvatarUri: Uri? = null
    private var avatarDialogFileLabel: TextView? = null

    private val pickVideoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            pendingUploadVideoUri = uri
            val size = queryFileSize(uri)
            val mb = String.format(Locale.US, "%.2f", size / (1024.0 * 1024.0))
            uploadDialogFileLabel?.text = if (size > MAX_VIDEO_BYTES) {
                "Файл: $mb МБ (превышает лимит 10 МБ!)"
            } else {
                "Выбрано видео: $mb МБ"
            }
        }
    }

    private val pickAvatarLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            pendingAvatarUri = uri
            val size = queryFileSize(uri)
            val kb = size / 1024L
            avatarDialogFileLabel?.text = if (size > MAX_AVATAR_BYTES) {
                "Аватар: $kb КБ (больше 500 КБ!)"
            } else {
                "Выбрана аватарка: $kb КБ"
            }
        }
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = activePlayer
            if (p != null && p.duration > 0) {
                val pos = ((p.currentPosition * 1000L) / p.duration).toInt().coerceIn(0, 1000)
                progressBar.progress = pos
            }
            uiHandler.postDelayed(this, 200)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            scope.launch { checkForNewVideos() }
            uiHandler.postDelayed(this, 20_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playbackSpeed = prefs.getFloat("speed", 1.0f)
        startWithSound = prefs.getBoolean("sound", true)
        restoreSessionFromPrefs()

        if (!prefs.getBoolean("age_ok", false)) {
            showAgeGate()
        } else {
            buildMainUi()
            loadInitialFeed()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        killAllAudioNow()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            killAllAudioNow()
        } else {
            restoreAudioIfNeeded()
        }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (!isTopResumedActivity) {
            killAllAudioNow()
        } else {
            restoreAudioIfNeeded()
        }
    }

    override fun onPause() {
        super.onPause()
        killAllAudioNow()
    }

    override fun onStop() {
        super.onStop()
        killAllAudioNow()
    }

    override fun onResume() {
        super.onResume()
        restoreAudioIfNeeded()
    }

    private fun killAllAudioNow() {
        var wasPlaying = false
        val rv = if (::viewPager.isInitialized) viewPager.getChildAt(0) as? RecyclerView else null
        if (rv != null) {
            for (i in 0 until rv.childCount) {
                val vh = rv.getChildViewHolder(rv.getChildAt(i)) as? FeedViewHolder ?: continue
                vh.boundPlayer?.let { p ->
                    if (p.isPlaying || p.playWhenReady) wasPlaying = true
                    p.volume = 0f
                    p.playWhenReady = false
                    p.pause()
                }
            }
        }
        activePlayer?.let { p ->
            if (p.isPlaying || p.playWhenReady) wasPlaying = true
            p.volume = 0f
            p.playWhenReady = false
            p.pause()
        }
        if (wasPlaying && !manualPaused) {
            mutedByLeave = true
        }
    }

    private fun restoreAudioIfNeeded() {
        if (!::viewPager.isInitialized || manualPaused) return
        val item = getCurrentItem() ?: return
        if (!isVideoUrl(item.url)) return
        val p = activePlayer ?: return
        p.volume = if (startWithSound) 1f else 0f
        p.setPlaybackSpeed(playbackSpeed)
        if (mutedByLeave) {
            mutedByLeave = false
            p.playWhenReady = true
            p.play()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        killAllAudioNow()
        uiHandler.removeCallbacksAndMessages(null)
        activePlayer?.release()
        scope.cancel()
    }

    private fun showAgeGate() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#080808"))
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        val msg = TextView(this).apply {
            text = "Контент на данном ресурсе может быть не предназначен для лиц, не достигших 18 лет.\nПродолжая просмотр, вы подтверждаете свое совершеннолетие."
            setTextColor(Color.parseColor("#999999"))
            textSize = 14f
            gravity = Gravity.CENTER
        }
        val btn = Button(this).apply {
            text = "Мне есть 18 лет и более"
            setTextColor(Color.WHITE)
            background = pillBg("#FF2B55", 12)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setOnClickListener {
                prefs.edit().putBoolean("age_ok", true).apply()
                buildMainUi()
                loadInitialFeed()
            }
        }
        root.addView(msg, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) })
        root.addView(btn, LinearLayout.LayoutParams(-2, -2))
        setContentView(root)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMainUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        viewPager = ViewPager2(this).apply {
            orientation = ViewPager2.ORIENTATION_VERTICAL
            offscreenPageLimit = 1
        }
        adapter = FeedAdapter()
        viewPager.adapter = adapter
        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                onFeedPageSelected(position)
            }
        })
        root.addView(viewPager, FrameLayout.LayoutParams(-1, -1))

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(8))
        }

        val chipBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg("#CC141418", 999, "#26FFFFFF")
            setPadding(dp(6), dp(5), dp(12), dp(5))
            setOnClickListener {
                val cur = getCurrentItem() ?: return@setOnClickListener
                if (cur.authorId.isNotEmpty()) openUserProfileSheet(cur.authorId, getAuthorDisplay(cur))
                else toast("Локальный ролик GitHub")
            }
        }
        chipAvatar = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        chipTitle = TextView(this).apply {
            text = "Загрузка..."
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        chipAuthor = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#9E9EA8"))
            textSize = 11f
            maxLines = 1
            setPadding(dp(6), 0, 0, 0)
        }
        chipBox.addView(chipAvatar, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) })
        chipBox.addView(chipTitle, LinearLayout.LayoutParams(0, -2, 1f))
        chipBox.addView(chipAuthor, LinearLayout.LayoutParams(-2, -2))

        topBar.addView(chipBox, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        topBar.addView(makeCircleBtn("🔍") { openSearchSheet() }, circleParams())
        topBar.addView(makeCircleBtn("＋") { openUploadSheet() }, circleParams().apply { leftMargin = dp(6) })
        topBar.addView(makeCircleBtn("👤") { openAuthSheet() }, circleParams().apply { leftMargin = dp(6) })
        topBar.addView(makeCircleBtn("⚙️") { openSettingsSheet() }, circleParams().apply { leftMargin = dp(6) })

        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        newBannerBtn = TextView(this).apply {
            text = "↑ Вышло новое видео · Обновить ленту"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = pillBg("#FF2B55", 999)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            setOnClickListener { applyNewVideosToFeed() }
        }
        root.addView(newBannerBtn, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(68)
        })

        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, dp(12), dp(42))
        }
        likeBtn = makeCircleBtn("❤️") { toggleCurrentLike() }
        likeCountTxt = makeCountText("0")
        val cmtBtn = makeCircleBtn("💬") { openCommentsSheet() }
        commentCountTxt = makeCountText("0")
        val shareBtn = makeCircleBtn("↗") { shareCurrentItem() }
        val shareTxt = makeCountText("Share")

        rail.addView(likeBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        rail.addView(likeCountTxt, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(12) })
        rail.addView(cmtBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        rail.addView(commentCountTxt, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(12) })
        rail.addView(shareBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        rail.addView(shareTxt, LinearLayout.LayoutParams(-2, -2))

        root.addView(rail, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))

        progressBar = SeekBar(this).apply {
            max = 1000
            setPadding(0, 0, 0, 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val p = activePlayer
                        if (p != null && p.duration > 0) {
                            p.seekTo((p.duration * progress) / 1000L)
                        }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(progressBar, FrameLayout.LayoutParams(-1, dp(16), Gravity.BOTTOM))

        setContentView(root)
        uiHandler.post(progressRunnable)
        uiHandler.postDelayed(pollRunnable, 20_000L)
    }

    inner class FeedViewHolder(val root: FrameLayout) : RecyclerView.ViewHolder(root) {
        val playerView: PlayerView = PlayerView(root.context).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
        }
        val imageView: ImageView = ImageView(root.context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        val pauseBadge: TextView = TextView(root.context).apply {
            text = "❚❚"
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            background = pillBg("#AA000000", 999, "#33FFFFFF")
            visibility = View.GONE
        }
        val heartPopBadge: TextView = TextView(root.context).apply {
            text = "❤️"
            textSize = 56f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val spinner: ProgressBar = ProgressBar(root.context).apply {
            visibility = View.GONE
        }
        var boundPlayer: ExoPlayer? = null
        private var pendingSingleTap: Runnable? = null
        private var lastTapUpTime = 0L

        init {
            root.setBackgroundColor(Color.BLACK)
            root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
            root.addView(imageView, FrameLayout.LayoutParams(-1, -1))
            root.addView(spinner, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
            root.addView(pauseBadge, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
            root.addView(heartPopBadge, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

            var downX = 0f
            var downY = 0f
            root.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        downY = ev.y
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = abs(ev.x - downX)
                        val dy = abs(ev.y - downY)
                        if (dx < dp(14) && dy < dp(14)) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapUpTime < 260L) {
                                lastTapUpTime = 0L
                                pendingSingleTap?.let { uiHandler.removeCallbacks(it) }
                                pendingSingleTap = null
                                triggerDoubleTapLike(this)
                            } else {
                                lastTapUpTime = now
                                val tapAction = Runnable {
                                    togglePlayPauseOnHolder(this)
                                }
                                pendingSingleTap = tapAction
                                uiHandler.postDelayed(tapAction, 260L)
                            }
                        }
                        false
                    }
                    else -> false
                }
            }
        }
    }

    inner class FeedAdapter : RecyclerView.Adapter<FeedViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FeedViewHolder {
            return FeedViewHolder(FrameLayout(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(-1, -1)
            })
        }

        override fun getItemCount(): Int = feedList.size

        override fun onBindViewHolder(holder: FeedViewHolder, position: Int) {
            val item = feedList[position]
            holder.pauseBadge.visibility = View.GONE
            holder.heartPopBadge.visibility = View.GONE
            holder.spinner.visibility = View.GONE
            holder.boundPlayer?.release()
            holder.boundPlayer = null
            holder.playerView.player = null

            if (isVideoUrl(item.url)) {
                holder.imageView.visibility = View.GONE
                holder.playerView.visibility = View.VISIBLE
            } else {
                holder.playerView.visibility = View.GONE
                holder.imageView.visibility = View.VISIBLE
                holder.imageView.load(item.url)
            }

            if (position == viewPager.currentItem) {
                attachPlayerToHolder(holder, item, position)
            }
        }

        override fun onViewRecycled(holder: FeedViewHolder) {
            super.onViewRecycled(holder)
            if (holder.boundPlayer == activePlayer) {
                activePlayer = null
            }
            holder.boundPlayer?.release()
            holder.boundPlayer = null
            holder.playerView.player = null
        }
    }

    private fun onFeedPageSelected(position: Int) {
        if (position !in feedList.indices) return
        val item = feedList[position]
        markUrlSeen(item.url)
        refreshTopAndRailUi()

        val rv = viewPager.getChildAt(0) as? RecyclerView ?: return
        for (i in 0 until rv.childCount) {
            val vh = rv.getChildViewHolder(rv.getChildAt(i)) as? FeedViewHolder ?: continue
            if (vh.bindingAdapterPosition != position) {
                vh.boundPlayer?.let { p ->
                    p.volume = 0f
                    p.pause()
                }
                vh.pauseBadge.visibility = View.GONE
            }
        }

        val currentHolder = rv.findViewHolderForAdapterPosition(position) as? FeedViewHolder
        if (currentHolder != null) {
            attachPlayerToHolder(currentHolder, item, position)
        }

        if (position >= feedList.size - 2 && allItems.isNotEmpty()) {
            val more = rankRecommendations(allItems, item.id)
            val start = feedList.size
            feedList.addAll(more)
            adapter.notifyItemRangeInserted(start, more.size)
        }
    }

    private fun attachPlayerToHolder(holder: FeedViewHolder, item: FeedItem, position: Int) {
        activePosition = position
        manualPaused = false
        mutedByLeave = false
        holder.pauseBadge.visibility = View.GONE

        if (!isVideoUrl(item.url)) {
            activePlayer?.release()
            activePlayer = null
            progressBar.progress = 1000
            return
        }

        activePlayer?.release()
        val player = ExoPlayer.Builder(this).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            volume = if (startWithSound) 1f else 0f
            setPlaybackSpeed(playbackSpeed)
            setMediaItem(MediaItem.fromUri(item.url))
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    holder.spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                }
            })
            prepare()
            playWhenReady = true
        }
        holder.boundPlayer = player
        holder.playerView.player = player
        activePlayer = player
    }

    private fun togglePlayPauseOnHolder(holder: FeedViewHolder) {
        val p = holder.boundPlayer ?: return
        manualPaused = !manualPaused
        if (manualPaused) {
            p.volume = 0f
            p.pause()
            holder.pauseBadge.visibility = View.VISIBLE
        } else {
            p.volume = if (startWithSound) 1f else 0f
            p.setPlaybackSpeed(playbackSpeed)
            p.play()
            holder.pauseBadge.visibility = View.GONE
        }
    }

    private fun triggerDoubleTapLike(holder: FeedViewHolder) {
        holder.heartPopBadge.apply {
            visibility = View.VISIBLE
            alpha = 1f
            scaleX = 0.6f
            scaleY = 0.6f
            animate()
                .scaleX(1.2f)
                .scaleY(1.2f)
                .alpha(0f)
                .setDuration(450L)
                .withEndAction { visibility = View.GONE }
                .start()
        }

        val item = getCurrentItem() ?: return
        val uid = currentUserId ?: run {
            toast("Войди в аккаунт, чтобы ставить лайки")
            return
        }
        if (!item.likedByMe) {
            item.likedByMe = true
            item.likes += 1
            refreshTopAndRailUi()
            scope.launch {
                try {
                    val body = JSONObject().put("target_id", item.targetId).put("user_id", uid).toString()
                    httpPost("$SUPABASE_URL/rest/v1/post_likes", body)
                } catch (_: Exception) {}
            }
        }
    }

    private fun loadInitialFeed() {
        scope.launch {
            loadProfiles()
            val loaded = mutableListOf<FeedItem>()

            try {
                val resp = httpGet(
                    "$SUPABASE_URL/rest/v1/posts?select=*&order=created_at.desc&limit=100",
                    auth = false
                )
                val arr = JSONArray(resp)
                for (i in 0 until arr.length()) {
                    loaded.add(parseDbPost(arr.getJSONObject(i)))
                }
            } catch (_: Exception) {}

            try {
                val resp = httpGet(
                    "https://api.github.com/repos/$GH_USER/$GH_REPO/contents/$GH_FOLDER",
                    isGithub = true
                )
                val arr = JSONArray(resp)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("type") == "file") {
                        val name = obj.optString("name")
                        loaded.add(
                            FeedItem(
                                id = "gh_$name",
                                targetId = "gh:$name",
                                title = name,
                                tags = "github media",
                                author = GH_USER,
                                authorId = "",
                                createdAt = null,
                                url = obj.optString("download_url"),
                                source = "gh"
                            )
                        )
                    }
                }
            } catch (_: Exception) {}

            hydrateInteractions(loaded)

            allItems.clear()
            allItems.addAll(loaded)
            feedList.clear()
            feedList.addAll(rankRecommendations(allItems))
            adapter.notifyDataSetChanged()
            refreshTopAndRailUi()
        }
    }

    private fun parseDbPost(o: JSONObject): FeedItem {
        val id = o.optString("id")
        return FeedItem(
            id = id,
            targetId = "db:$id",
            title = o.optString("title"),
            tags = o.optString("tags"),
            author = o.optString("author_name"),
            authorId = o.optString("author_id"),
            createdAt = o.optString("created_at").ifEmpty { null },
            url = o.optString("media_url"),
            source = "db"
        )
    }

    private fun rankRecommendations(items: List<FeedItem>, excludeId: String? = null): List<FeedItem> {
        val seen = prefs.getStringSet("seen_urls", emptySet()) ?: emptySet()
        val pool = items.filter { excludeId == null || it.id != excludeId }.ifEmpty { items }
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        return pool.map { item ->
            var score = 0.0
            if (item.source == "db" && !item.createdAt.isNullOrEmpty()) {
                val parsed = runCatching { fmt.parse(item.createdAt.take(19))?.time }.getOrNull()
                val ageHours = if (parsed != null) max(0.0, (System.currentTimeMillis() - parsed) / 3600000.0) else 48.0
                score += when {
                    ageHours <= 1 -> 85.0
                    ageHours <= 6 -> 65.0
                    ageHours <= 24 -> 45.0
                    ageHours <= 72 -> 25.0
                    else -> max(2.0, 15.0 - ageHours / 24.0)
                }
            } else {
                score += 12.0
            }
            score += min(35.0, ln(1.0 + item.likes) * 8.0 + ln(1.0 + item.comments.size) * 6.0)
            score += if (!seen.contains(item.url)) 40.0 else -35.0
            score += Random.nextDouble(0.0, 26.0)
            item to score
        }.sortedByDescending { it.second }.map { it.first }
    }

    private suspend fun checkForNewVideos() {
        if (allItems.isEmpty()) return
        try {
            val resp = httpGet(
                "$SUPABASE_URL/rest/v1/posts?select=*&order=created_at.desc&limit=20",
                auth = false
            )
            val arr = JSONArray(resp)
            val existingIds = allItems.map { it.id }.toSet()
            val pendingIds = pendingNewItems.map { it.id }.toSet()
            val fresh = mutableListOf<FeedItem>()

            for (i in 0 until arr.length()) {
                val it = parseDbPost(arr.getJSONObject(i))
                if (it.id !in existingIds && it.id !in pendingIds) {
                    fresh.add(it)
                }
            }
            if (fresh.isNotEmpty()) {
                loadProfiles()
                hydrateInteractions(fresh)
                pendingNewItems.addAll(fresh)
                newBannerBtn.text = if (pendingNewItems.size == 1) {
                    "↑ Вышло новое видео · Обновить ленту"
                } else {
                    "↑ Новых видео: ${pendingNewItems.size} · Обновить ленту"
                }
                newBannerBtn.visibility = View.VISIBLE
            }
        } catch (_: Exception) {}
    }

    private fun applyNewVideosToFeed() {
        if (pendingNewItems.isEmpty()) {
            newBannerBtn.visibility = View.GONE
            return
        }
        val added = pendingNewItems.toList()
        pendingNewItems.clear()
        newBannerBtn.visibility = View.GONE

        allItems.addAll(0, added)
        val insertPos = (viewPager.currentItem + 1).coerceAtMost(feedList.size)
        feedList.addAll(insertPos, added)
        adapter.notifyItemRangeInserted(insertPos, added.size)
        viewPager.setCurrentItem(insertPos, false)
        toast("Добавлено новых видео: ${added.size}")
    }

    private suspend fun loadProfiles() {
        try {
            val resp = httpGet("$SUPABASE_URL/rest/v1/profiles?select=id,username,avatar_url", auth = false)
            val arr = JSONArray(resp)
            profilesMap.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id")
                profilesMap[id] = Profile(id, o.optString("username"), o.optString("avatar_url"))
            }
            currentUserId?.let { uid -> currentProfile = profilesMap[uid] }
        } catch (_: Exception) {}
    }

    private suspend fun hydrateInteractions(items: List<FeedItem>) {
        if (items.isEmpty()) return
        val byTarget = items.associateBy { it.targetId }
        val commentById = mutableMapOf<String, CommentItem>()
        items.forEach {
            it.likes = 0
            it.likedByMe = false
            it.comments.clear()
        }

        try {
            val resp = httpGet("$SUPABASE_URL/rest/v1/post_likes?select=target_id,user_id", auth = false)
            val arr = JSONArray(resp)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val target = byTarget[o.optString("target_id")] ?: continue
                target.likes++
                if (currentUserId != null && o.optString("user_id") == currentUserId) {
                    target.likedByMe = true
                }
            }
        } catch (_: Exception) {}

        try {
            val resp = httpGet(
                "$SUPABASE_URL/rest/v1/post_comments?select=id,target_id,user_id,author_name,text,created_at,parent_id,reply_to_author&order=created_at.asc",
                auth = false
            )
            val arr = JSONArray(resp)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val target = byTarget[o.optString("target_id")] ?: continue
                val rawTime = o.optString("created_at")
                val shortTime = if (rawTime.length >= 16) rawTime.substring(11, 16) else ""
                val c = CommentItem(
                    id = o.optString("id"),
                    userId = o.optString("user_id"),
                    author = o.optString("author_name", "user"),
                    text = o.optString("text"),
                    time = shortTime,
                    parentId = o.optString("parent_id").takeIf { it.isNotEmpty() && it != "null" },
                    replyToAuthor = o.optString("reply_to_author")
                )
                target.comments.add(c)
                if (c.id.isNotEmpty()) commentById[c.id] = c
            }
        } catch (_: Exception) {}

        try {
            val resp = httpGet("$SUPABASE_URL/rest/v1/comment_likes?select=comment_id,user_id", auth = false)
            val arr = JSONArray(resp)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val c = commentById[o.optString("comment_id")] ?: continue
                c.likes++
                if (currentUserId != null && o.optString("user_id") == currentUserId) {
                    c.likedByMe = true
                }
            }
        } catch (_: Exception) {}
    }

    private fun getCurrentItem(): FeedItem? = feedList.getOrNull(viewPager.currentItem)

    private fun getAuthorDisplay(item: FeedItem): String {
        if (item.authorId.isNotEmpty()) {
            profilesMap[item.authorId]?.username?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return item.author.ifEmpty { GH_USER }
    }

    private fun getAuthorAvatar(item: FeedItem): String {
        return profilesMap[item.authorId]?.avatarUrl ?: ""
    }

    private fun refreshTopAndRailUi() {
        val item = getCurrentItem() ?: return
        chipTitle.text = item.title
        chipAuthor.text = "@${getAuthorDisplay(item)}"
        val av = getAuthorAvatar(item)
        if (av.isNotEmpty()) {
            chipAvatar.visibility = View.VISIBLE
            chipAvatar.load(av) { transformations(CircleCropTransformation()) }
        } else {
            chipAvatar.visibility = View.GONE
        }
        likeBtn.background = if (item.likedByMe) pillBg("#38FF2B55", 999, "#FF2B55") else pillBg("#1FFFFFFF", 999, "#24FFFFFF")
        likeCountTxt.text = item.likes.toString()
        commentCountTxt.text = item.comments.size.toString()
    }

    private fun toggleCurrentLike() {
        val item = getCurrentItem() ?: return
        val uid = currentUserId ?: run {
            toast("Войди в аккаунт, чтобы ставить лайки")
            openAuthSheet()
            return
        }

        val wasLiked = item.likedByMe
        item.likedByMe = !wasLiked
        item.likes = max(0, item.likes + if (item.likedByMe) 1 else -1)
        refreshTopAndRailUi()

        scope.launch {
            try {
                if (wasLiked) {
                    val encTarget = URLEncoder.encode(item.targetId, "UTF-8")
                    httpDelete("$SUPABASE_URL/rest/v1/post_likes?target_id=eq.$encTarget&user_id=eq.$uid")
                } else {
                    val body = JSONObject().put("target_id", item.targetId).put("user_id", uid).toString()
                    httpPost("$SUPABASE_URL/rest/v1/post_likes", body)
                }
            } catch (e: Exception) {
                item.likedByMe = wasLiked
                item.likes = max(0, item.likes + if (wasLiked) 1 else -1)
                refreshTopAndRailUi()
                toast(e.message ?: "Ошибка лайка")
            }
        }
    }

    private fun openCommentsSheet() {
        val item = getCurrentItem() ?: return
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141418"))
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }

        val title = TextView(this).apply {
            text = "Комментарии (${item.comments.size})"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(title, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val scroll = ScrollView(this)
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listBox)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(8) })

        var replyParentId: String? = null
        var replyToNick = ""

        val replyBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg("#1FFFFFFF", 8)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }
        val replyBarTxt = TextView(this).apply {
            setTextColor(Color.parseColor("#CCCCCC"))
            textSize = 12f
        }
        val cancelReplyBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setPadding(dp(8), 0, dp(4), 0)
            setOnClickListener {
                replyParentId = null
                replyToNick = ""
                replyBar.visibility = View.GONE
            }
        }
        replyBar.addView(replyBarTxt, LinearLayout.LayoutParams(0, -2, 1f))
        replyBar.addView(cancelReplyBtn)
        root.addView(replyBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        fun rebuildCommentsList() {
            title.text = "Комментарии (${item.comments.size})"
            listBox.removeAllViews()
            if (item.comments.isEmpty()) {
                listBox.addView(TextView(this).apply {
                    text = "Пока пусто. Напиши первый комментарий!"
                    setTextColor(Color.parseColor("#888888"))
                    textSize = 13f
                })
                return
            }

            val ordered = orderCommentsTree(item.comments)
            for ((c, isReply) in ordered) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = pillBg(if (isReply) "#14FFFFFF" else "#1FFFFFFF", 10)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                val topRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val prof = profilesMap[c.userId]
                val nick = prof?.username?.takeIf { it.isNotEmpty() } ?: c.author
                val avImg = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = pillBg("#2A2A32", 999)
                }
                if (!prof?.avatarUrl.isNullOrEmpty()) {
                    avImg.load(prof!!.avatarUrl) { transformations(CircleCropTransformation()) }
                }
                val authorTxt = TextView(this).apply {
                    text = "@$nick"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setOnClickListener {
                        if (c.userId.isNotEmpty()) {
                            dialog.dismiss()
                            openUserProfileSheet(c.userId, nick)
                        }
                    }
                }
                val timeTxt = TextView(this).apply {
                    text = c.time
                    setTextColor(Color.parseColor("#888888"))
                    textSize = 11f
                }
                topRow.addView(avImg, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(6) })
                topRow.addView(authorTxt, LinearLayout.LayoutParams(0, -2, 1f))
                topRow.addView(timeTxt)

                val bodyTxt = TextView(this).apply {
                    text = if (c.replyToAuthor.isNotEmpty()) "→ @${c.replyToAuthor}  ${c.text}" else c.text
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    setPadding(0, dp(4), 0, dp(6))
                }

                val actionsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val likeCmtBtn = TextView(this).apply {
                    text = "${if (c.likedByMe) "❤️" else "🤍"} ${c.likes}"
                    setTextColor(if (c.likedByMe) Color.parseColor("#FF2B55") else Color.parseColor("#AAAAAA"))
                    textSize = 11f
                    setPadding(0, 0, dp(14), 0)
                    setOnClickListener {
                        val uid = currentUserId ?: run {
                            toast("Войди в аккаунт")
                            return@setOnClickListener
                        }
                        val prev = c.likedByMe
                        c.likedByMe = !prev
                        c.likes = max(0, c.likes + if (c.likedByMe) 1 else -1)
                        rebuildCommentsList()
                        scope.launch {
                            try {
                                if (prev) {
                                    httpDelete("$SUPABASE_URL/rest/v1/comment_likes?comment_id=eq.${c.id}&user_id=eq.$uid")
                                } else {
                                    val b = JSONObject().put("comment_id", c.id).put("user_id", uid).toString()
                                    httpPost("$SUPABASE_URL/rest/v1/comment_likes", b)
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
                val replyBtn = TextView(this).apply {
                    text = "Ответить"
                    setTextColor(Color.parseColor("#AAAAAA"))
                    textSize = 11f
                    setPadding(0, 0, dp(14), 0)
                    setOnClickListener {
                        replyParentId = c.id
                        replyToNick = nick
                        replyBarTxt.text = "Ответ @$nick"
                        replyBar.visibility = View.VISIBLE
                    }
                }
                actionsRow.addView(likeCmtBtn)
                actionsRow.addView(replyBtn)

                if (currentUserId != null && c.userId == currentUserId && c.id.isNotEmpty()) {
                    val delBtn = TextView(this).apply {
                        text = "Удалить"
                        setTextColor(Color.parseColor("#FF5C7A"))
                        textSize = 11f
                        setOnClickListener {
                            val uid = currentUserId ?: return@setOnClickListener
                            scope.launch {
                                try {
                                    httpDelete("$SUPABASE_URL/rest/v1/post_comments?id=eq.${c.id}&user_id=eq.$uid")
                                    item.comments.removeAll { it.id == c.id || it.parentId == c.id }
                                    rebuildCommentsList()
                                    refreshTopAndRailUi()
                                } catch (e: Exception) {
                                    toast(e.message ?: "Ошибка удаления")
                                }
                            }
                        }
                    }
                    actionsRow.addView(delBtn)
                }

                card.addView(topRow)
                card.addView(bodyTxt)
                card.addView(actionsRow)

                listBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(8)
                    if (isReply) leftMargin = dp(18)
                })
            }
        }

        rebuildCommentsList()

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this).apply {
            hint = "Написать комментарий..."
            setHintTextColor(Color.parseColor("#777777"))
            setTextColor(Color.WHITE)
            textSize = 13f
            background = pillBg("#1FFFFFFF", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val sendBtn = Button(this).apply {
            text = "Отправить"
            setTextColor(Color.WHITE)
            background = pillBg("#FF2B55", 10)
            setOnClickListener {
                val uid = currentUserId ?: run {
                    toast("Войди в аккаунт")
                    openAuthSheet()
                    return@setOnClickListener
                }
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setOnClickListener
                val authorName = currentProfile?.username ?: currentUserEmail?.substringBefore("@") ?: "user"
                val pId = replyParentId
                val rTo = replyToNick
                input.setText("")
                replyParentId = null
                replyToNick = ""
                replyBar.visibility = View.GONE

                scope.launch {
                    try {
                        val payload = JSONObject()
                            .put("target_id", item.targetId)
                            .put("user_id", uid)
                            .put("author_name", authorName)
                            .put("text", text)
                            .put("parent_id", pId ?: JSONObject.NULL)
                            .put("reply_to_author", rTo)
                            .toString()
                        val res = httpPost("$SUPABASE_URL/rest/v1/post_comments", payload, preferReturn = true)
                        val arr = JSONArray(res)
                        val created = arr.getJSONObject(0)
                        item.comments.add(
                            CommentItem(
                                id = created.optString("id"),
                                userId = uid,
                                author = authorName,
                                text = text,
                                time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()),
                                parentId = pId,
                                replyToAuthor = rTo
                            )
                        )
                        rebuildCommentsList()
                        refreshTopAndRailUi()
                    } catch (e: Exception) {
                        toast(e.message ?: "Ошибка отправки")
                    }
                }
            }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        inputRow.addView(sendBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(inputRow, LinearLayout.LayoutParams(-1, -2))

        val sheetHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt()
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, sheetHeight))
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        )
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let { sheet ->
                sheet.layoutParams.height = sheetHeight
                BottomSheetBehavior.from(sheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
                ViewCompat.setOnApplyWindowInsetsListener(sheet) { v, insets ->
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                    v.setPadding(0, 0, 0, max(imeBottom, navBottom))
                    insets
                }
                ViewCompat.requestApplyInsets(sheet)
            }
        }
        dialog.show()
    }

    private fun orderCommentsTree(comments: List<CommentItem>): List<Pair<CommentItem, Boolean>> {
        val byId = comments.associateBy { it.id }
        val roots = mutableListOf<CommentItem>()
        val children = mutableMapOf<String, MutableList<CommentItem>>()

        fun findRoot(c: CommentItem): String? {
            var cur: CommentItem? = c
            val seen = mutableSetOf<String>()
            while (cur?.parentId != null && byId.containsKey(cur.parentId) && seen.add(cur.id)) {
                cur = byId[cur.parentId]
            }
            return if (cur != null && cur.id != c.id) cur.id else null
        }

        for (c in comments) {
            val r = findRoot(c)
            if (r == null) roots.add(c)
            else children.getOrPut(r) { mutableListOf() }.add(c)
        }

        val out = mutableListOf<Pair<CommentItem, Boolean>>()
        for (r in roots) {
            out.add(r to false)
            children[r.id]?.forEach { out.add(it to true) }
        }
        return out
    }

    private fun openUserProfileSheet(userId: String, fallbackNick: String) {
        val dialog = BottomSheetDialog(this)
        val prof = profilesMap[userId] ?: Profile(userId, fallbackNick, "")
        val userPosts = allItems.filter { it.authorId == userId }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#141418"))
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        val av = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = pillBg("#26FFFFFF", 999)
        }
        if (prof.avatarUrl.isNotEmpty()) {
            av.load(prof.avatarUrl) { transformations(CircleCropTransformation()) }
        }
        val nickTxt = TextView(this).apply {
            text = "@${prof.username}"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(2))
        }
        val statsTxt = TextView(this).apply {
            text = "${userPosts.size} видео"
            setTextColor(Color.parseColor("#999999"))
            textSize = 12f
        }

        val grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(p: ViewGroup, vt: Int): RecyclerView.ViewHolder {
                    val tile = FrameLayout(p.context).apply {
                        layoutParams = ViewGroup.LayoutParams(-1, dp(130))
                        setPadding(dp(2), dp(2), dp(2), dp(2))
                    }
                    val tv = TextView(p.context).apply {
                        setTextColor(Color.WHITE)
                        textSize = 11f
                        gravity = Gravity.BOTTOM or Gravity.START
                        background = pillBg("#22222A", 8)
                        setPadding(dp(6), dp(6), dp(6), dp(6))
                    }
                    tile.addView(tv, FrameLayout.LayoutParams(-1, -1))
                    return object : RecyclerView.ViewHolder(tile) {}
                }
                override fun getItemCount() = userPosts.size
                override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                    val item = userPosts[pos]
                    val tv = (h.itemView as FrameLayout).getChildAt(0) as TextView
                    tv.text = "${item.title}\n❤️ ${item.likes}"
                    h.itemView.setOnClickListener {
                        dialog.dismiss()
                        jumpToFeedItem(item)
                    }
                }
            }
        }

        root.addView(av, LinearLayout.LayoutParams(dp(72), dp(72)))
        root.addView(nickTxt)
        root.addView(statsTxt, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(12) })
        root.addView(grid, LinearLayout.LayoutParams(-1, dp(300)))

        dialog.setContentView(root)
        dialog.show()
    }

    private fun openSearchSheet() {
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141418"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val queryInput = EditText(this).apply {
            hint = "Поиск по названию, тегам или автору..."
            setHintTextColor(Color.parseColor("#777777"))
            setTextColor(Color.WHITE)
            background = pillBg("#1FFFFFFF", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(resultsBox) }

        fun renderMatches(q: String) {
            resultsBox.removeAllViews()
            val low = q.trim().lowercase()
            val matches = allItems.filter {
                it.title.lowercase().contains(low) ||
                    it.tags.lowercase().contains(low) ||
                    getAuthorDisplay(it).lowercase().contains(low)
            }.take(30)

            for (m in matches) {
                val row = TextView(this).apply {
                    text = "${m.title}  ·  @${getAuthorDisplay(m)}"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    background = pillBg("#1FFFFFFF", 8)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setOnClickListener {
                        dialog.dismiss()
                        jumpToFeedItem(m)
                    }
                }
                resultsBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            }
        }

        queryInput.setOnKeyListener { _, _, _ ->
            renderMatches(queryInput.text.toString())
            false
        }
        renderMatches("")

        root.addView(queryInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(320)))
        dialog.setContentView(root)
        dialog.show()
    }

    private fun openUploadSheet() {
        val uid = currentUserId ?: run {
            toast("Сначала войди в аккаунт")
            openAuthSheet()
            return
        }
        pendingUploadVideoUri = null
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141418"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val fileLabel = TextView(this).apply {
            text = "Видео не выбрано (лимит 10 МБ)"
            setTextColor(Color.parseColor("#AAAAAA"))
            textSize = 12f
        }
        uploadDialogFileLabel = fileLabel

        val pickBtn = Button(this).apply {
            text = "Выбрать видеофайл"
            setTextColor(Color.WHITE)
            background = pillBg("#26FFFFFF", 10)
            setOnClickListener { pickVideoLauncher.launch("video/*") }
        }
        val titleInput = EditText(this).apply {
            hint = "Название ролика"
            setHintTextColor(Color.parseColor("#777777"))
            setTextColor(Color.WHITE)
            background = pillBg("#1FFFFFFF", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val tagsInput = EditText(this).apply {
            hint = "Теги через пробел"
            setHintTextColor(Color.parseColor("#777777"))
            setTextColor(Color.WHITE)
            background = pillBg("#1FFFFFFF", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val publishBtn = Button(this).apply {
            text = "Опубликовать"
            setTextColor(Color.WHITE)
            background = pillBg("#FF2B55", 10)
            setOnClickListener {
                val uri = pendingUploadVideoUri ?: run {
                    toast("Выбери видеофайл")
                    return@setOnClickListener
                }
                val title = titleInput.text.toString().trim()
                if (title.isEmpty()) {
                    toast("Введи название")
                    return@setOnClickListener
                }
                val size = queryFileSize(uri)
                if (size > MAX_VIDEO_BYTES) {
                    toast("Файл больше 10 МБ")
                    return@setOnClickListener
                }
                isEnabled = false
                text = "Загрузка..."

                scope.launch {
                    try {
                        val bytes = withContext(Dispatchers.IO) {
                            contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        } ?: throw IllegalStateException("Не удалось прочитать файл")

                        val mime = contentResolver.getType(uri) ?: "video/mp4"
                        val ext = if (mime.contains("webm")) "webm" else "mp4"
                        val storagePath = "$uid/${System.currentTimeMillis()}.$ext"

                        httpUploadStorage("videos", storagePath, bytes, mime)
                        val publicUrl = "$SUPABASE_URL/storage/v1/object/public/videos/$storagePath"
                        val authorName = currentProfile?.username ?: currentUserEmail?.substringBefore("@") ?: "user"

                        val postJson = JSONObject()
                            .put("title", title)
                            .put("tags", tagsInput.text.toString().trim())
                            .put("media_url", publicUrl)
                            .put("author_name", authorName)
                            .put("author_id", uid)
                            .toString()

                        val inserted = httpPost("$SUPABASE_URL/rest/v1/posts", postJson, preferReturn = true)
                        val newItem = parseDbPost(JSONArray(inserted).getJSONObject(0))
                        allItems.add(0, newItem)
                        dialog.dismiss()
                        jumpToFeedItem(newItem)
                        toast("Видео опубликовано!")
                    } catch (e: Exception) {
                        isEnabled = true
                        text = "Опубликовать"
                        toast(e.message ?: "Ошибка загрузки")
                    }
                }
            }
        }

        root.addView(pickBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        root.addView(fileLabel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        root.addView(titleInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        root.addView(tagsInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        root.addView(publishBtn, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(root)
        dialog.show()
    }

    private fun openAuthSheet() {
        pendingAvatarUri = null
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141418"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val statusTxt = TextView(this).apply {
            text = if (currentUserId != null) {
                "Вошёл как @${currentProfile?.username ?: currentUserEmail}"
            } else {
                "Не выполнен вход"
            }
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        val emailInput = EditText(this).apply {
            hint = "Email"
            inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setHintTextColor(Color.parseColor("#777777"))
            setTextColor(Color.WHITE)
            background = pillBg("#1FFFFFFF", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val passInput = EditText(this).apply {
            hint = "Пароль (мин. 6 символов)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setHintTextColor(Color.parseColor("#777777"))
            setTextColor(Color.WHITE)
            background = pillBg("#1FFFFFFF", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val loginBtn = Button(this).apply {
            text = "Войти"
            setTextColor(Color.WHITE)
            background = pillBg("#FF2B55", 10)
            setOnClickListener {
                scope.launch {
                    try {
                        signInWithEmail(emailInput.text.toString().trim(), passInput.text.toString(), isSignUp = false)
                        dialog.dismiss()
                        toast("Вход выполнен")
                    } catch (e: Exception) {
                        toast(e.message ?: "Ошибка входа")
                    }
                }
            }
        }
        val regBtn = Button(this).apply {
            text = "Регистрация"
            setTextColor(Color.WHITE)
            background = pillBg("#26FFFFFF", 10)
            setOnClickListener {
                scope.launch {
                    try {
                        signInWithEmail(emailInput.text.toString().trim(), passInput.text.toString(), isSignUp = true)
                        dialog.dismiss()
                        toast("Аккаунт создан")
                    } catch (e: Exception) {
                        toast(e.message ?: "Ошибка регистрации")
                    }
                }
            }
        }
        val logoutBtn = Button(this).apply {
            text = "Выйти"
            setTextColor(Color.WHITE)
            background = pillBg("#26FFFFFF", 10)
            setOnClickListener {
                clearSession()
                dialog.dismiss()
                toast("Вы вышли из аккаунта")
            }
        }
        btnRow.addView(loginBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        btnRow.addView(regBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        btnRow.addView(logoutBtn, LinearLayout.LayoutParams(-2, -2))

        root.addView(statusTxt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        root.addView(emailInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        root.addView(passInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        root.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        val uid = currentUserId
        if (uid != null) {
            val nickInput = EditText(this).apply {
                setText(currentProfile?.username ?: "")
                hint = "Никнейм"
                setHintTextColor(Color.parseColor("#777777"))
                setTextColor(Color.WHITE)
                background = pillBg("#1FFFFFFF", 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val avLabel = TextView(this).apply {
                text = "Аватарка до 500 КБ"
                setTextColor(Color.parseColor("#AAAAAA"))
                textSize = 12f
            }
            avatarDialogFileLabel = avLabel

            val pickAvBtn = Button(this).apply {
                text = "Выбрать аватарку"
                setTextColor(Color.WHITE)
                background = pillBg("#26FFFFFF", 10)
                setOnClickListener { pickAvatarLauncher.launch("image/*") }
            }
            val saveProfBtn = Button(this).apply {
                text = "Сохранить профиль"
                setTextColor(Color.WHITE)
                background = pillBg("#FF2B55", 10)
                setOnClickListener {
                    val cleanNick = nickInput.text.toString().trim().removePrefix("@")
                    if (cleanNick.isEmpty()) {
                        toast("Введи ник")
                        return@setOnClickListener
                    }
                    isEnabled = false
                    text = "Сохранение..."

                    scope.launch {
                        try {
                            var avUrl = currentProfile?.avatarUrl ?: ""
                            val avUri = pendingAvatarUri
                            if (avUri != null) {
                                if (queryFileSize(avUri) > MAX_AVATAR_BYTES) {
                                    throw IllegalStateException("Аватарка больше 500 КБ")
                                }
                                val bytes = withContext(Dispatchers.IO) {
                                    contentResolver.openInputStream(avUri)?.use { it.readBytes() }
                                } ?: throw IllegalStateException("Ошибка чтения фото")
                                val mime = contentResolver.getType(avUri) ?: "image/jpeg"
                                val ext = when {
                                    mime.contains("png") -> "png"
                                    mime.contains("webp") -> "webp"
                                    mime.contains("gif") -> "gif"
                                    else -> "jpg"
                                }
                                val path = "$uid/avatar_${System.currentTimeMillis()}.$ext"
                                httpUploadStorage("avatars", path, bytes, mime)
                                avUrl = "$SUPABASE_URL/storage/v1/object/public/avatars/$path"
                            }

                            val payload = JSONObject()
                                .put("id", uid)
                                .put("username", cleanNick)
                                .put("avatar_url", avUrl)
                                .toString()
                            httpUpsertProfile(payload)
                            profilesMap[uid] = Profile(uid, cleanNick, avUrl)
                            currentProfile = profilesMap[uid]
                            refreshTopAndRailUi()
                            dialog.dismiss()
                            toast("Профиль сохранён")
                        } catch (e: Exception) {
                            isEnabled = true
                            text = "Сохранить профиль"
                            toast(e.message ?: "Ошибка сохранения")
                        }
                    }
                }
            }
            val myProfBtn = Button(this).apply {
                text = "Мой профиль"
                setTextColor(Color.WHITE)
                background = pillBg("#26FFFFFF", 10)
                setOnClickListener {
                    dialog.dismiss()
                    openUserProfileSheet(uid, currentProfile?.username ?: "me")
                }
            }

            root.addView(nickInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            root.addView(pickAvBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
            root.addView(avLabel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            root.addView(saveProfBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            root.addView(myProfBtn, LinearLayout.LayoutParams(-1, -2))
        }

        dialog.setContentView(root)
        dialog.show()
    }

    private fun openSettingsSheet() {
        val speeds = listOf(0.5f, 1.0f, 1.5f, 2.0f)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Скорость видео")
            .setItems(labels) { _, which ->
                playbackSpeed = speeds[which]
                prefs.edit().putFloat("speed", playbackSpeed).apply()
                activePlayer?.setPlaybackSpeed(playbackSpeed)
                toast("Скорость: ${playbackSpeed}x")
            }
            .setNeutralButton(if (startWithSound) "Звук: Вкл" else "Звук: Выкл") { _, _ ->
                startWithSound = !startWithSound
                prefs.edit().putBoolean("sound", startWithSound).apply()
                activePlayer?.volume = if (startWithSound) 1f else 0f
                toast(if (startWithSound) "Звук включён" else "Звук выключен")
            }
            .show()
    }

    private fun shareCurrentItem() {
        val item = getCurrentItem() ?: return
        val url = "https://tailznic.github.io/?m=${URLEncoder.encode(item.title, "UTF-8")}"
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("video", url))
        toast("Ссылка скопирована")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }, "Поделиться"))
    }

    private fun jumpToFeedItem(target: FeedItem) {
        val idx = feedList.indexOfFirst { it.id == target.id }
        if (idx >= 0) {
            viewPager.setCurrentItem(idx, false)
        } else {
            val pos = (viewPager.currentItem + 1).coerceAtMost(feedList.size)
            feedList.add(pos, target)
            adapter.notifyItemInserted(pos)
            viewPager.setCurrentItem(pos, false)
        }
    }

    private suspend fun signInWithEmail(email: String, password: String, isSignUp: Boolean) {
        val endpoint = if (isSignUp) {
            "$SUPABASE_URL/auth/v1/signup"
        } else {
            "$SUPABASE_URL/auth/v1/token?grant_type=password"
        }
        val body = JSONObject().put("email", email).put("password", password).toString()
        val resp = httpPost(endpoint, body, useBearer = false)
        val json = JSONObject(resp)
        val token = json.optString("access_token")
        val user = json.optJSONObject("user")
        val uid = user?.optString("id") ?: ""

        if (token.isEmpty() || uid.isEmpty()) {
            throw IllegalStateException(json.optString("msg", "Проверь данные или подтверди email"))
        }
        accessToken = token
        currentUserId = uid
        currentUserEmail = email
        prefs.edit()
            .putString("token", token)
            .putString("uid", uid)
            .putString("email", email)
            .apply()

        if (isSignUp) {
            val defaultNick = email.substringBefore("@").take(24)
            httpUpsertProfile(
                JSONObject().put("id", uid).put("username", defaultNick).put("avatar_url", "").toString()
            )
        }
        loadProfiles()
        hydrateInteractions(allItems)
        refreshTopAndRailUi()
    }

    private fun restoreSessionFromPrefs() {
        accessToken = prefs.getString("token", null)
        currentUserId = prefs.getString("uid", null)
        currentUserEmail = prefs.getString("email", null)
    }

    private fun clearSession() {
        accessToken = null
        currentUserId = null
        currentUserEmail = null
        currentProfile = null
        prefs.edit().remove("token").remove("uid").remove("email").apply()
    }

    private fun readUtf8Body(res: okhttp3.Response): String {
        val bytes = res.body?.bytes() ?: return ""
        return String(bytes, Charsets.UTF_8)
    }

    private suspend fun httpGet(url: String, auth: Boolean = true, isGithub: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).apply {
                if (!isGithub) {
                    addHeader("apikey", SUPABASE_KEY)
                    if (auth && accessToken != null) addHeader("Authorization", "Bearer $accessToken")
                    else addHeader("Authorization", "Bearer $SUPABASE_KEY")
                }
            }.build()
            http.newCall(req).execute().use { res ->
                val txt = readUtf8Body(res)
                if (!res.isSuccessful) throw IllegalStateException(extractError(txt, res.code))
                txt
            }
        }

    private suspend fun httpPost(
        url: String,
        jsonBody: String,
        useBearer: Boolean = true,
        preferReturn: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("Authorization", "Bearer ${if (useBearer && accessToken != null) accessToken else SUPABASE_KEY}")
            .apply { if (preferReturn) addHeader("Prefer", "return=representation") }
            .build()
        http.newCall(req).execute().use { res ->
            val txt = readUtf8Body(res)
            if (!res.isSuccessful) throw IllegalStateException(extractError(txt, res.code))
            txt
        }
    }

    private suspend fun httpUpsertProfile(jsonBody: String) = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$SUPABASE_URL/rest/v1/profiles")
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("Authorization", "Bearer ${accessToken ?: SUPABASE_KEY}")
            .addHeader("Prefer", "resolution=merge-duplicates,return=representation")
            .build()
        http.newCall(req).execute().use { res ->
            val txt = readUtf8Body(res)
            if (!res.isSuccessful) throw IllegalStateException(extractError(txt, res.code))
        }
    }

    private suspend fun httpDelete(url: String) = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .delete()
            .addHeader("apikey", SUPABASE_KEY)
            .addHeader("Authorization", "Bearer ${accessToken ?: SUPABASE_KEY}")
            .build()
        http.newCall(req).execute().use { res ->
            val txt = readUtf8Body(res)
            if (!res.isSuccessful) throw IllegalStateException(extractError(txt, res.code))
        }
    }

    private suspend fun httpUploadStorage(bucket: String, path: String, bytes: ByteArray, mime: String) =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$SUPABASE_URL/storage/v1/object/$bucket/$path")
                .post(bytes.toRequestBody(mime.toMediaType()))
                .addHeader("apikey", SUPABASE_KEY)
                .addHeader("Authorization", "Bearer ${accessToken ?: SUPABASE_KEY}")
                .addHeader("x-upsert", "false")
                .build()
            http.newCall(req).execute().use { res ->
                val txt = readUtf8Body(res)
                if (!res.isSuccessful) throw IllegalStateException(extractError(txt, res.code))
            }
        }

    private fun extractError(raw: String, code: Int): String =
        runCatching {
            val j = JSONObject(raw)
            j.optString("message").ifEmpty { j.optString("error_description").ifEmpty { j.optString("error") } }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "HTTP $code"

    private fun queryFileSize(uri: Uri): Long {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return 0L
    }

    private fun isVideoUrl(url: String): Boolean =
        url.substringBefore("?").lowercase().let {
            it.endsWith(".mp4") || it.endsWith(".webm") || it.endsWith(".mov") || it.endsWith(".m4v")
        }

    private fun markUrlSeen(url: String) {
        val set = (prefs.getStringSet("seen_urls", emptySet()) ?: emptySet()).toMutableSet()
        set.add(url)
        prefs.edit().putStringSet("seen_urls", set).apply()
    }

    private fun makeCircleBtn(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 15f
        gravity = Gravity.CENTER
        background = pillBg("#1FFFFFFF", 999, "#24FFFFFF")
        setOnClickListener { onClick() }
    }

    private fun makeCountText(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 11f
        gravity = Gravity.CENTER
    }

    private fun circleParams() = LinearLayout.LayoutParams(dp(40), dp(40))

    private fun pillBg(fillHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
