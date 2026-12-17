package com.rayneo.sonicbridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var permissionStatusText: TextView
    private lateinit var permissionButton: Button
    private lateinit var serverStatusText: TextView
    private lateinit var serverToggleButton: Button
    private lateinit var trackTitleText: TextView
    private lateinit var trackArtistText: TextView
    private lateinit var trackLyricText: TextView
    private lateinit var trackMetaText: TextView
    private lateinit var coverView: ImageView
    private lateinit var fingerprintText: TextView

    private val snapshotListener: (MediaSnapshot) -> Unit = { snap ->
        runOnUiThread { renderSnapshot(snap) }
    }

    private val serverListener: (ServerRuntimeInfo) -> Unit = { info ->
        runOnUiThread { renderServerInfo(info) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        // Load TLS fingerprint metadata without forcing an always-on background service
        OnDemandBridgeController.preloadTlsInfo(this)
    }

    override fun onStart() {
        super.onStart()
        BridgeState.addSnapshotListener(snapshotListener)
        BridgeState.addLyricListener(snapshotListener)
        BridgeState.addServerListener(serverListener)
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onStop() {
        BridgeState.removeSnapshotListener(snapshotListener)
        BridgeState.removeLyricListener(snapshotListener)
        BridgeState.removeServerListener(serverListener)
        super.onStop()
    }

    private fun refreshUi() {
        val granted = isNotificationListenerEnabled()
        permissionStatusText.text = if (granted) {
            "● 通知使用权：已开启（按需模式 · 播放音频时自动唤醒）"
        } else {
            "○ 通知使用权：未开启（点击下方按钮授权）"
        }
        permissionStatusText.setTextColor(if (granted) Color.parseColor("#6FF0C2") else Color.parseColor("#FFD166"))
        permissionButton.visibility = if (granted) View.GONE else View.VISIBLE

        renderServerInfo(BridgeState.serverInfo)
        renderSnapshot(BridgeState.snapshot)
    }

    private fun renderServerInfo(info: ServerRuntimeInfo) {
        serverStatusText.text = when {
            info.running && info.idleCountdownActive ->
                "● WSS 按需运行中 · 60 秒无播放/无连接将自动休眠\n  局域网: wss://${info.lanIp}:${info.port}/media"
            info.running ->
                "● WSS 按需运行中 · 已连接眼镜 ${info.clientCount} 台\n  局域网: wss://${info.lanIp}:${info.port}/media\n  本机: wss://127.0.0.1:${info.port}/media"
            !info.lastError.isNullOrBlank() ->
                "✕ 服务启动异常：${info.lastError}"
            else ->
                "○ 休眠待机中（不占后台 · 播放音乐/播客时自动唤醒）"
        }

        serverToggleButton.text = if (info.running) "立即休眠服务" else "手动唤醒 WSS（60s 空闲自动休眠）"
        fingerprintText.text = if (info.fingerprintSha256.isNotEmpty()) {
            "SHA-256: ${info.fingerprintSha256.take(24)}..."
        } else {
            "SHA-256: 初始化中..."
        }
    }

    private fun renderSnapshot(snap: MediaSnapshot) {
        trackTitleText.text = snap.title.ifBlank { "暂无正在播放的音频" }
        trackArtistText.text = snap.artist.ifBlank { "打开 QQ音乐 / 网易云 / Spotify / 小宇宙 播放即自动唤醒" }
        trackLyricText.text = snap.lyric.ifBlank { "" }
        trackLyricText.visibility = if (snap.lyric.isBlank()) View.GONE else View.VISIBLE
        val stateLabel = if (snap.playing) "播放中" else "已暂停"
        val pkg = snap.packageName.ifBlank { "未检测到播放器" }
        trackMetaText.text = "$stateLabel · $pkg"
        if (snap.coverBitmap != null) {
            coverView.setImageBitmap(snap.coverBitmap)
        } else {
            coverView.setImageResource(android.R.drawable.ic_media_play)
        }
    }

    private fun copyPairingCode(useLanIp: Boolean) {
        // Wake WSS briefly so pairing succeeds right away; will auto-sleep in 60s if unused
        OnDemandBridgeController.wake(this, reason = "copy_pairing")
        val info = BridgeState.serverInfo
        if (info.fingerprintSha256.isBlank()) {
            Toast.makeText(this, "证书正在初始化，请稍等 1 秒再点", Toast.LENGTH_SHORT).show()
            return
        }
        val host = if (useLanIp && info.lanIp.isNotBlank()) info.lanIp else "127.0.0.1"
        val pairing = "sonic-bridge://wss://$host:${info.port}/media#${info.fingerprintSha256}"
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Sonic Bridge Pairing", pairing))
        Toast.makeText(this, "已唤醒服务并复制配对码（$host）\n切回雷鸟应用点右上角连接图标即可配对", Toast.LENGTH_LONG).show()
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val expected = ComponentName(this, MediaNotificationListener::class.java).flattenToString()
        return flat.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun buildUi(): View {
        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#08120F"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(44), dp(20), dp(32))
        }

        val header = TextView(this).apply {
            text = "Sonic Bridge"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#6FF0C2"))
        }
        container.addView(header)

        val subtitle = TextView(this).apply {
            text = "雷鸟 iO 按需媒体桥接 · 播放自动唤醒 · 闲置自动休眠"
            textSize = 13f
            setTextColor(Color.parseColor("#8FB5A6"))
            setPadding(0, dp(4), 0, dp(18))
        }
        container.addView(subtitle)

        // Card 1: Permission & On-demand Server
        val statusCard = makeCard()
        permissionStatusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#FFD166"))
        }
        statusCard.addView(permissionStatusText)

        permissionButton = makeButton("开启「通知使用权」", "#2A7A5F") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        statusCard.addView(permissionButton, marginTop(10))

        serverStatusText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#DCEEE6"))
            setPadding(0, dp(12), 0, 0)
        }
        statusCard.addView(serverStatusText)

        fingerprintText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#7EA394"))
            setPadding(0, dp(6), 0, 0)
        }
        statusCard.addView(fingerprintText)

        serverToggleButton = makeButton("手动唤醒 WSS", "#1B3A30") {
            if (BridgeState.serverInfo.running) {
                OnDemandBridgeController.sleep(this)
            } else {
                OnDemandBridgeController.wake(this, reason = "manual_ui")
            }
        }
        statusCard.addView(serverToggleButton, marginTop(10))
        container.addView(statusCard)

        // Card 2: Live Media Preview + Test Controls
        val mediaCard = makeCard()
        val mediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        trackTitleText = TextView(this).apply {
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4FFF9"))
            maxLines = 1
        }
        trackArtistText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#9CC4B4"))
            setPadding(0, dp(4), 0, 0)
            maxLines = 1
        }
        trackLyricText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#6FF0C2"))
            setPadding(0, dp(6), 0, 0)
            maxLines = 2
            visibility = View.GONE
        }
        trackMetaText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#6E9183"))
            setPadding(0, dp(6), 0, 0)
        }
        textCol.addView(trackTitleText)
        textCol.addView(trackArtistText)
        textCol.addView(trackLyricText)
        textCol.addView(trackMetaText)

        coverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#152E26"))
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72)).apply {
                leftMargin = dp(12)
            }
        }
        mediaRow.addView(textCol)
        mediaRow.addView(coverView)
        mediaCard.addView(mediaRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        btnRow.addView(makeCompactButton("上一首") { BridgeState.dispatchAction("previous") }, weightLp(0, 6))
        btnRow.addView(makeCompactButton("播放 / 暂停") { BridgeState.dispatchAction("toggle") }, weightLp(6, 6))
        btnRow.addView(makeCompactButton("下一首") { BridgeState.dispatchAction("next") }, weightLp(6, 0))
        mediaCard.addView(btnRow)
        container.addView(mediaCard, marginTop(14))

        // Card 3: Pairing Actions
        val pairCard = makeCard()
        val pairTitle = TextView(this).apply {
            text = "与雷鸟 iO 眼镜应用配对"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4FFF9"))
        }
        pairCard.addView(pairTitle)

        val pairHint = TextView(this).apply {
            text = "点击复制配对码会自动临时唤醒 WSS 服务；随后切回雷鸟眼镜应用点右上角连接图标即可自动配对（无需常驻后台）。"
            textSize = 12f
            setTextColor(Color.parseColor("#8FB5A6"))
            setPadding(0, dp(6), 0, dp(12))
        }
        pairCard.addView(pairHint)

        pairCard.addView(makeButton("复制局域网配对码（推荐）", "#2A7A5F") { copyPairingCode(useLanIp = true) })
        pairCard.addView(makeButton("复制本机回环配对码 (127.0.0.1)", "#1B3A30") { copyPairingCode(useLanIp = false) }, marginTop(8))
        container.addView(pairCard, marginTop(14))

        root.addView(container)
        return root
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#10231E"))
                cornerRadius = dp(16).toFloat()
            }
        }
    }

    private fun makeButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F4FFF9"))
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun makeCompactButton(label: String, onClick: () -> Unit): Button {
        return makeButton(label, "#1B3A30", onClick)
    }

    private fun marginTop(dpVal: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(dpVal) }
    }

    private fun weightLp(leftDp: Int, rightDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(leftDp)
            rightMargin = dp(rightDp)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
