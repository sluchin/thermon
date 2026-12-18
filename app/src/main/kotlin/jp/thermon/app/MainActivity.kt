/*
 * Copyright (c) 2026 Tetsuya Higashi
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package jp.thermon.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import jp.thermon.core.ChartRange
import jp.thermon.core.ChartWindow
import jp.thermon.core.NodeSnapshot
import jp.thermon.core.ReadingStore
import jp.thermon.core.ReadingsRepository
import jp.thermon.core.customWindow
import jp.thermon.core.loadSnapshot
import jp.thermon.core.loadStoredSnapshot
import jp.thermon.core.parseNodes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/** ログのタグ. */
private const val TAG = "Readings"

/** ミリ秒を, 秒にするための値. */
private const val MILLIS_PER_SECOND = 1000L

/** 起動したときと, 日付を消したときの範囲. */
private val DEFAULT_RANGE = ChartRange.HOUR_6

/**
 * 温度と湿度の 2 つのグラフに, 機器 (室内, 室外など) を選んで重ねて表示する画面.
 *
 * 機器は, local.properties の thermon.nodes (コンマ区切りの MAC アドレス. 「MAC アドレス=室外」のように
 * 表示名を付けられる) で指定する.
 * グラフの範囲 (1 時間, 6 時間, 24 時間) は, 上のボタンで選ぶ. 機器は, グラフの上のボタンで選ぶ.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var root: ScrollView
    private var panel: ChartsPanel? = null
    private var nodes: List<String> = emptyList()
    private var rangeBar: RangeBar? = null
    private var repository: ReadingsRepository? = null
    private var store: ReadingStore? = null
    private var preset: ChartRange? = DEFAULT_RANGE
    private var dates: Pair<LocalDate, LocalDate>? = null
    private var loadJob: Job? = null

    /** 取り出しの世代 (画面のスレッドだけで, 読み書きする). */
    private var generation = 0

    /**
     * 画面を作って, 測定値を取り出して表示する.
     *
     * @param savedInstanceState 保存した状態
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root =
            ScrollView(this).apply {
                clipToPadding = false
                addView(content)
            }
        padForSystemBars(root)
        setContentView(root)

        requestNotificationPermission()
        val specs = parseNodes(BuildConfig.NODES)
        if (BuildConfig.IDENTITY_POOL_ID.isEmpty() || specs.isEmpty()) {
            content.addView(TextView(this).apply { text = getString(R.string.not_configured) })
            return
        }
        content.addView(createRangeBar().container)
        nodes = specs.map { it.node }
        panel = ChartsPanel(this, specs).also { content.addView(it.container) }
        repository = AwsClients.readings()
        store = SqliteReadingStore.get(this)
        OutdoorAlertWorker.schedule(this)
        reload()
    }

    /** 室外の通知のために, 通知の許可を求める (Android 13 以降. 許可済みなら何も出ない). */
    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
    }

    /**
     * 範囲を選ぶ部品 (近道のボタンと, 開始と終了の日付) を作る.
     *
     * @return 範囲を選ぶ部品
     */
    private fun createRangeBar(): RangeBar =
        RangeBar(
            this,
            ZoneId.systemDefault(),
            onPreset = { selected ->
                preset = selected
                dates = null
                reload()
            },
            onDates = { from, to ->
                preset = null
                dates = from to to
                reload()
            },
            onClear = {
                preset = DEFAULT_RANGE
                dates = null
                reload()
            },
        ).also { rangeBar = it }

    /**
     * 選んでいる範囲の窓を作る (近道なら現在までの範囲. 日付ならその日の 0 時から).
     *
     * @param nowTs 現在の時刻 (UNIX 時刻 (s))
     * @return 窓
     */
    private fun currentWindow(nowTs: Long): ChartWindow {
        val range = preset
        val picked = dates
        return when {
            range != null -> range.window(nowTs)
            picked != null ->
                customWindow(
                    picked.first,
                    picked.second,
                    ZoneId.systemDefault(),
                    nowTs,
                )
            else -> DEFAULT_RANGE.window(nowTs)
        }
    }

    /**
     * 機器ごとに, 測定値を取り出して, 表示する (取り出し中の処理があれば, 止める).
     *
     * 端末に保存した測定値を, すぐに表示する. そのあと, AWS の新しい測定値を, 機器ごとに並べて取り出し,
     * 取り出せた機器から表示を更新する. 取り出しに失敗した機器は, エラーのメッセージを表示する
     * (ほかの機器は, 続ける).
     */
    private fun reload() {
        val source = repository
        val saved = store
        val view = panel
        if (source != null && saved != null && view != null) {
            val nowTs = System.currentTimeMillis() / MILLIS_PER_SECOND
            val window = currentWindow(nowTs)
            rangeBar?.show(preset)
            // 止める処理は, 通信の後始末を, 呼んだスレッドで行うので, 画面のスレッドでは呼ばない
            val old = loadJob
            if (old != null) {
                scope.launch { old.cancel() }
            }
            generation += 1
            val current = generation
            view.showLoading()
            loadJob =
                scope.launch {
                    val loaded = mutableMapOf<String, Result<NodeSnapshot>>()
                    // 端末に保存した測定値を, すぐに表示する (AWS への接続を待たない)
                    // (保存した測定値のない機器は, 取り出し中のままにする)
                    for (node in nodes) {
                        val stored = runCatching { loadStoredSnapshot(saved, node, window) }
                        if (stored.getOrNull()?.latest != null) {
                            loaded[node] = stored
                        }
                    }
                    ensureActive()
                    show(view, loaded, current)
                    // AWS の新しい測定値を, 機器ごとに並べて取り出して, 取り出せたものから表示を更新する
                    coroutineScope {
                        for (node in nodes) {
                            launch {
                                val result =
                                    runCatching { loadSnapshot(source, saved, node, window, nowTs) }
                                        .onSuccess {
                                            AppLog.d(
                                                TAG,
                                            ) { "Loaded the readings of $node" }
                                        }.onFailure {
                                            AppLog.w(
                                                TAG,
                                                "Could not load the readings of $node",
                                                it,
                                            )
                                        }
                                // 範囲を選び直して, 止められたときは, 古い結果を表示しない
                                ensureActive()
                                val shown =
                                    synchronized(loaded) {
                                        loaded[node] = result
                                        loaded.toMap()
                                    }
                                show(view, shown, current)
                            }
                        }
                    }
                }
        }
    }

    /**
     * 結果を, 画面のスレッドで表示する.
     *
     * @param view 表示する部品
     * @param shown 機器の識別子ごとの結果
     * @param current 取り出しの世代 (範囲を選び直したあとの、古い結果は表示しない)
     */
    private fun show(
        view: ChartsPanel,
        shown: Map<String, Result<NodeSnapshot>>,
        current: Int,
    ) {
        runOnUiThread {
            if (current == generation) {
                view.show(shown.toMap(), ZoneId.systemDefault())
            }
        }
    }

    /**
     * メニュー (アプリのログを見る) を作る. 選ぶと, ログの画面 ([LogActivity]) を開く.
     *
     * @param menu メニュー
     * @return メニューを出すので, true
     */
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(R.string.menu_log).setOnMenuItemClickListener {
            startActivity(Intent(this, LogActivity::class.java))
            true
        }
        return true
    }

    /** 画面を閉じるときに, 取り出し中の処理を止める. */
    override fun onDestroy() {
        Thread { scope.cancel() }.start()
        super.onDestroy()
    }
}
