package ua.streamcast.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private val osdHandler = Handler(Looper.getMainLooper())
    private val hideOsdRunnable = Runnable {
        if (channelDrawer.visibility != View.VISIBLE) {
            osdBar.visibility = View.GONE
        }
    }
    private val stableReadyRunnable = Runnable {
        retryCount = 0
        osdError.visibility = View.GONE
    }
    private var pendingRetryRunnable: Runnable? = null

    private var player: ExoPlayer? = null
    private var hlsSourceFactory: HlsMediaSource.Factory? = null
    private var progressiveSourceFactory: ProgressiveMediaSource.Factory? = null
    private lateinit var playerView: PlayerView
    private lateinit var playerBuffering: ProgressBar
    private lateinit var channelDrawer: LinearLayout
    private lateinit var osdBar: LinearLayout
    private lateinit var osdMeta: TextView
    private lateinit var osdTitle: TextView
    private lateinit var osdError: TextView
    private lateinit var drawerHeader: TextView
    private lateinit var btnCategoryCycle: Button
    private lateinit var recyclerChannels: RecyclerView

    private var allChannels: List<TvChannel> = emptyList()
    private var filteredChannels: List<TvChannel> = emptyList()
    private var categories: List<String> = listOf("Усі")
    private var categoryIndex = 0
    private var activeChannel: TvChannel? = null
    private val progressiveChannelIds = mutableSetOf<String>()
    private var retryCount = 0
    private val maxAutoRetries = 4
    private lateinit var adapter: ChannelAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        // Immersive fullscreen on phones & Android TV
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        prefs = Prefs(this)
        val session = prefs.getSession()
        if (session == null) {
            openSettings()
            return
        }

        playerView = findViewById(R.id.playerView)
        playerBuffering = findViewById(R.id.playerBuffering)
        channelDrawer = findViewById(R.id.channelDrawer)
        osdBar = findViewById(R.id.osdBar)
        osdMeta = findViewById(R.id.osdMeta)
        osdTitle = findViewById(R.id.osdTitle)
        osdError = findViewById(R.id.osdError)
        drawerHeader = findViewById(R.id.drawerHeader)
        btnCategoryCycle = findViewById(R.id.btnCategoryCycle)
        recyclerChannels = findViewById(R.id.recyclerChannels)

        adapter = ChannelAdapter { channel ->
            tuneChannel(channel)
            closeDrawer()
        }
        recyclerChannels.layoutManager = LinearLayoutManager(this)
        recyclerChannels.adapter = adapter

        findViewById<FrameLayout>(R.id.playerRoot).setOnClickListener {
            if (channelDrawer.visibility == View.VISIBLE) {
                closeDrawer()
            } else {
                revealOsd()
            }
        }
        findViewById<Button>(R.id.btnRetryStream).setOnClickListener {
            activeChannel?.let { tuneChannel(it) }
        }
        findViewById<Button>(R.id.btnPrevChannel).setOnClickListener { stepChannel(-1) }
        findViewById<Button>(R.id.btnNextChannel).setOnClickListener { stepChannel(1) }
        findViewById<Button>(R.id.btnToggleDrawer).setOnClickListener {
            if (channelDrawer.visibility == View.VISIBLE) closeDrawer() else openDrawer()
        }
        btnCategoryCycle.setOnClickListener { cycleCategory() }
        findViewById<Button>(R.id.btnServerSettings).setOnClickListener { openSettings() }

        initPlayer(session.allowSelfSigned)
        loadPortal(session)
    }

    private fun initPlayer(allowSelfSigned: Boolean) {
        val okHttpClient = ApiClient.buildOkHttpClient(allowSelfSigned)
        val dataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("StreamCastTV-Android/1.1")
        val retryPolicy = DefaultLoadErrorHandlingPolicy(5)

        hlsSourceFactory = HlsMediaSource.Factory(dataSourceFactory)
            .setAllowChunklessPreparation(false)
            .setLoadErrorHandlingPolicy(retryPolicy)
        progressiveSourceFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(retryPolicy)

        player = ExoPlayer.Builder(this)
            .build()
            .also { exo ->
                playerView.player = exo
                exo.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        playerBuffering.visibility =
                            if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                        if (state == Player.STATE_READY) {
                            osdHandler.removeCallbacks(stableReadyRunnable)
                            osdHandler.postDelayed(stableReadyRunnable, 5000)
                        } else {
                            osdHandler.removeCallbacks(stableReadyRunnable)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        osdHandler.removeCallbacks(stableReadyRunnable)
                        val ch = activeChannel ?: return

                        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                            exo.seekToDefaultPosition()
                            exo.prepare()
                            exo.playWhenReady = true
                            return
                        }

                        val isManifestError =
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                                error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED

                        if (isManifestError && !progressiveChannelIds.contains(ch.id)) {
                            progressiveChannelIds.add(ch.id)
                            playerBuffering.visibility = View.VISIBLE
                            osdError.visibility = View.GONE
                            startChannelPlayback(ch, forceProgressive = true)
                            return
                        }

                        val httpCode = extractHttpResponseCode(error)
                        val isRecoverable =
                            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                                error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
                                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                                error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED

                        if (isRecoverable && retryCount < maxAutoRetries) {
                            retryCount += 1
                            val delayMs = when (retryCount) {
                                1 -> 1500L
                                2 -> 2500L
                                3 -> 4000L
                                else -> 5500L
                            }
                            val codeSuffix = if (httpCode != null) " (HTTP $httpCode)" else ""
                            playerBuffering.visibility = View.VISIBLE
                            osdError.text = "Відновлення потоку$codeSuffix · спроба $retryCount/$maxAutoRetries…"
                            osdError.visibility = View.VISIBLE
                            revealOsd()

                            cancelPendingRetry()
                            val task = Runnable {
                                if (activeChannel?.id == ch.id) {
                                    startChannelPlayback(ch, forceProgressive = progressiveChannelIds.contains(ch.id))
                                }
                            }
                            pendingRetryRunnable = task
                            osdHandler.postDelayed(task, delayMs)
                            return
                        }

                        playerBuffering.visibility = View.GONE
                        val detail = if (httpCode != null) "HTTP $httpCode (${error.errorCodeName})" else error.errorCodeName
                        osdError.text = "Помилка потоку: $detail"
                        osdError.visibility = View.VISIBLE
                        revealOsd()
                    }
                })
            }
    }

    private fun extractHttpResponseCode(error: Throwable?): Int? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is HttpDataSource.InvalidResponseCodeException) {
                return cur.responseCode
            }
            cur = cur.cause
            depth += 1
        }
        return null
    }

    private fun cancelPendingRetry() {
        pendingRetryRunnable?.let { osdHandler.removeCallbacks(it) }
        pendingRetryRunnable = null
    }

    private fun loadPortal(session: SavedSession) {
        playerBuffering.visibility = View.VISIBLE
        scope.launch {
            val res = ApiClient.fetchPortalByToken(
                session.serverUrl,
                session.token,
                session.allowSelfSigned
            )
            res.onSuccess { payload ->
                allChannels = payload.channels
                val groups = payload.channels.map { it.group }.distinct()
                categories = listOf("Усі") + groups
                categoryIndex = 0
                applyCategoryFilter()

                val initial = allChannels.firstOrNull { it.id == session.lastChannelId }
                    ?: allChannels.firstOrNull()
                if (initial != null) {
                    tuneChannel(initial)
                } else {
                    playerBuffering.visibility = View.GONE
                    osdTitle.text = "Немає доступних каналів"
                    osdMeta.text = payload.serverName
                }
            }.onFailure { err ->
                playerBuffering.visibility = View.GONE
                osdTitle.text = "Помилка підключення"
                osdError.text = err.message ?: "Перевірте адресу сервера або токен"
                osdError.visibility = View.VISIBLE
                openDrawer()
            }
        }
    }

    private fun applyCategoryFilter() {
        val selectedCat = categories.getOrElse(categoryIndex) { "Усі" }
        btnCategoryCycle.text = selectedCat
        filteredChannels = if (selectedCat == "Усі") {
            allChannels
        } else {
            allChannels.filter { it.group == selectedCat }
        }
        drawerHeader.text = "Канали (${filteredChannels.size})"
        adapter.submitList(filteredChannels, activeChannel?.id)
    }

    private fun cycleCategory() {
        if (categories.size <= 1) return
        categoryIndex = (categoryIndex + 1) % categories.size
        applyCategoryFilter()
    }

    private fun tuneChannel(channel: TvChannel) {
        cancelPendingRetry()
        osdHandler.removeCallbacks(stableReadyRunnable)
        retryCount = 0
        activeChannel = channel
        prefs.saveLastChannelId(channel.id)
        adapter.setActiveChannelId(channel.id)

        osdMeta.text = "КАНАЛ #${channel.number.toString().padStart(2, '0')} · ${channel.group} · ${channel.resolution}"
        osdTitle.text = channel.name
        osdError.visibility = View.GONE
        playerBuffering.visibility = View.VISIBLE
        revealOsd()

        val preferProgressive =
            progressiveChannelIds.contains(channel.id) || channel.streamUrl.endsWith("/stream")
        startChannelPlayback(channel, forceProgressive = preferProgressive)
    }

    private fun startChannelPlayback(channel: TvChannel, forceProgressive: Boolean) {
        val exo = player ?: return
        val hlsFactory = hlsSourceFactory ?: return
        val progFactory = progressiveSourceFactory ?: return

        val mediaUrl = if (forceProgressive && channel.streamUrl.endsWith("/index.m3u8")) {
            channel.streamUrl.removeSuffix("/index.m3u8") + "/stream"
        } else {
            channel.streamUrl
        }
        val item = MediaItem.fromUri(mediaUrl)
        val source = if (forceProgressive) {
            progFactory.createMediaSource(item)
        } else {
            hlsFactory.createMediaSource(item)
        }
        exo.stop()
        exo.setMediaSource(source)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun stepChannel(delta: Int) {
        val pool = if (filteredChannels.isNotEmpty()) filteredChannels else allChannels
        if (pool.isEmpty()) return
        val idx = pool.indexOfFirst { it.id == activeChannel?.id }
        val next = if (idx < 0) 0 else (idx + delta + pool.size) % pool.size
        tuneChannel(pool[next])
    }

    private fun openDrawer() {
        channelDrawer.visibility = View.VISIBLE
        revealOsd()
        val idx = filteredChannels.indexOfFirst { it.id == activeChannel?.id }.coerceAtLeast(0)
        recyclerChannels.scrollToPosition(idx)
        recyclerChannels.post {
            recyclerChannels.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
        }
    }

    private fun closeDrawer() {
        channelDrawer.visibility = View.GONE
        scheduleOsdHide()
    }

    private fun revealOsd() {
        osdBar.visibility = View.VISIBLE
        scheduleOsdHide()
    }

    private fun scheduleOsdHide() {
        osdHandler.removeCallbacks(hideOsdRunnable)
        osdHandler.postDelayed(hideOsdRunnable, 4500)
    }

    private fun openSettings() {
        val intent = Intent(this, MainActivity::class.java)
        intent.putExtra("force_setup", true)
        startActivity(intent)
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        revealOsd()
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                stepChannel(-1)
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                stepChannel(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (channelDrawer.visibility != View.VISIBLE) {
                    stepChannel(-1)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (channelDrawer.visibility != View.VISIBLE) {
                    stepChannel(1)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MENU -> {
                if (channelDrawer.visibility != View.VISIBLE) {
                    openDrawer()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (channelDrawer.visibility == View.VISIBLE) {
                    cycleCategory()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (channelDrawer.visibility != View.VISIBLE) {
                    openDrawer()
                    return true
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                if (channelDrawer.visibility == View.VISIBLE) {
                    closeDrawer()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        cancelPendingRetry()
        osdHandler.removeCallbacks(stableReadyRunnable)
        osdHandler.removeCallbacks(hideOsdRunnable)
        player?.release()
        player = null
        super.onDestroy()
    }
}

private class ChannelAdapter(
    private val onClick: (TvChannel) -> Unit
) : RecyclerView.Adapter<ChannelAdapter.VH>() {

    private var items: List<TvChannel> = emptyList()
    private var activeId: String? = null

    fun submitList(list: List<TvChannel>, currentId: String?) {
        items = list
        activeId = currentId
        notifyDataSetChanged()
    }

    fun setActiveChannelId(id: String?) {
        activeId = id
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ch = items[position]
        holder.number.text = ch.number.toString().padStart(2, '0')
        holder.title.text = ch.name
        holder.group.text = "${ch.group} · ${ch.resolution}"
        holder.itemView.isSelected = ch.id == activeId
        holder.itemView.setOnClickListener { onClick(ch) }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val number: TextView = view.findViewById(R.id.itemNumber)
        val title: TextView = view.findViewById(R.id.itemTitle)
        val group: TextView = view.findViewById(R.id.itemGroup)
    }
}
