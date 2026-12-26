package com.haligali.messenger.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
import com.haligali.messenger.miniapp.CatalogApi
import com.haligali.messenger.miniapp.MiniApp
import com.haligali.messenger.miniapp.MiniAppManifest
import com.haligali.messenger.miniapp.MiniAppRegistry
import com.haligali.messenger.miniapp.MiniAppWidgets
import com.haligali.messenger.miniapp.WidgetRegistry
import com.haligali.messenger.util.AvatarPalette
import com.haligali.messenger.util.AvatarStore
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

/**
 * Экран «Мои приложения» в оформлении каталога «Боты и приложения».
 *
 * Показывает только установленные приложения — теми же карточками, что и каталог
 * (`item_bot_catalog`), поэтому вид и действия совпадают:
 *  - карточка открывает приложение (тап по строке или иконка запуска);
 *  - иконка виджета выносит приложение на главный экран (или убирает с него);
 *  - красная корзина удаляет приложение (с подтверждением).
 *
 * Данные берём из локального реестра установок (`MiniAppRegistry`) и манифеста
 * каталога; ничего не хардкодим — если метаданных нет, соответствующий блок скрыт.
 */
class MyMiniAppsActivity : BaseActivity() {

    private lateinit var list: LinearLayout
    private lateinit var emptyState: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_my_mini_apps)

        list = findViewById(R.id.list)
        emptyState = findViewById(R.id.emptyState)

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showHeaderMenu(it) }
        // Пустой экран ведёт в каталог, где приложения можно добавить.
        findViewById<View>(R.id.emptyAction).setOnClickListener { openCatalog() }

        // Быстро показываем кэш и потом обновляем с сервера (только API).
        render()
        MiniAppRegistry.refreshCatalogForce(this) { runOnUiThread { render() } }
        WidgetRegistry.refresh(this, force = false) { runOnUiThread { render() } }
        // Серверная синхронизация установок (user_item): установленные с сервера
        // появляются в «Моих», локально добавленные не удаляются.
        syncInstalledWithServer()
        BottomIsland.attach(this, BottomIsland.TAB_BOTS)
    }

    override fun onResume() {
        super.onResume()
        try { BottomIsland.updateBadges(this) } catch (_: Throwable) {}
        render()
        syncInstalledWithServer()
    }

    /** Меню шапки: обновить каталог, перейти в каталог и открыть мои публикации. */
    private fun showHeaderMenu(anchor: View) {
        val labels = listOf(
            getString(R.string.bots_refresh),
            getString(R.string.my_mini_apps_open_catalog),
            getString(R.string.my_mini_apps_my_publications)
        )
        com.haligali.messenger.ui.modal.ModalUi.showListPicker(
            this, anchor, getString(R.string.bots_menu), labels
        ) { idx ->
            when (idx) {
                0 -> MiniAppRegistry.refreshCatalogForce(this) { runOnUiThread { render() } }
                1 -> openCatalog()
                // «Мои публикации» открываем в mini app BotFather (та же вкладка, что и публикация).
                2 -> MiniAppRegistry.open(this, "botfather_app")
            }
        }
    }

    private fun openCatalog() {
        startActivity(Intent(this, BotsActivity::class.java))
        finish()
    }

    /** Пересобирает ленту установленных приложений карточками каталога. */
    private fun render() {
        val apps = MiniAppRegistry.installedApps(this)
        list.removeAllViews()

        if (apps.isEmpty()) {
            list.visibility = View.GONE
            emptyState.visibility = View.VISIBLE
            return
        }
        list.visibility = View.VISIBLE
        emptyState.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        // Заголовок секции — тот же item_bot_section, что и в каталоге
        // (без счётчика: порядок и вид совпадают с лентой «Боты и приложения»).
        val header = inflater.inflate(R.layout.item_bot_section, list, false) as TextView
        header.text = getString(R.string.catalog_section_installed)
        list.addView(header)

        for (app in apps) list.addView(bindRow(inflater, app))
    }

    /** Карточка установленного приложения — те же поля, что и в каталоге. */
    private fun bindRow(inflater: LayoutInflater, app: MiniApp): View {
        val v = inflater.inflate(R.layout.item_bot_catalog, list, false)
        val m: MiniAppManifest? = MiniAppRegistry.manifest(app.id)
        val title = app.title.ifBlank { m?.title ?: app.id }

        v.findViewById<TextView>(R.id.name).text = title

        // Ярлык типа: «WIDGET» для виджетов (голубой), «APP» для мини-приложений (янтарный).
        WidgetRegistry.loadCached(this)
        val isWidget = WidgetRegistry.byId(app.id) != null || app.id.endsWith("_widget")
        v.findViewById<TextView>(R.id.typeBadge).apply {
            setText(if (isWidget) R.string.catalog_badge_widget else R.string.catalog_badge_app)
            setBackgroundResource(if (isWidget) R.drawable.bg_cat_badge_widget else R.drawable.bg_cat_badge_app)
            visibility = View.VISIBLE
        }

        // Бейдж версии: показываем, только если версия реально задана.
        val versionBadge = v.findViewById<TextView>(R.id.versionBadge)
        val version = m?.version?.trim().orEmpty()
        if (version.isNotEmpty()) {
            versionBadge.text = version
            versionBadge.visibility = View.VISIBLE
        } else {
            versionBadge.visibility = View.GONE
        }

        // Бейдж «НОВЫЙ» — только при реальном флаге каталога.
        val newBadge = v.findViewById<TextView>(R.id.newBadge)
        newBadge.visibility = if (m?.badges?.contains("new") == true) View.VISIBLE else View.GONE

        // Описание: подзаголовок приложения (1–2 строки, с «…»).
        val desc = app.subtitle.ifBlank { m?.subtitle.orEmpty() }
        val descView = v.findViewById<TextView>(R.id.description)
        descView.text = desc
        descView.visibility = if (desc.isNotBlank()) View.VISIBLE else View.GONE

        // Единая мета-строка «@id · ★ 4.3 · 980 уст.»: юзернейм акцентом, остальное muted.
        val meta = mutableListOf<String>()
        if (m != null && m.ratingCount > 0 && m.ratingAvg >= 0) {
            meta.add(getString(R.string.bots_rating, String.format(Locale.ROOT, "%.1f", m.ratingAvg)))
        }
        val installs = m?.let { if (it.installs > 0) it.installs else it.users } ?: 0
        if (installs > 0) meta.add(getString(R.string.catalog_installs_short, installs))
        val stats = v.findViewById<TextView>(R.id.stats)
        val metaLine = android.text.SpannableStringBuilder("@").append(app.id)
        metaLine.setSpan(
            android.text.style.ForegroundColorSpan(getColor(R.color.hg_cat_link)),
            0, metaLine.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        if (meta.isNotEmpty()) metaLine.append(" · ").append(meta.joinToString(" · "))
        stats.text = metaLine
        stats.visibility = View.VISIBLE

        // Плашка категории (цветная, приглушённая) — как в каталоге.
        val pills = v.findViewById<LinearLayout>(R.id.catPills)
        val cat = m?.category.orEmpty()
        if (cat.isNotBlank()) {
            pills.addView(categoryPill(categoryLabel(cat)))
            pills.visibility = View.VISIBLE
        } else {
            pills.visibility = View.GONE
        }

        // Фото/логотип приложения — как в каталоге: сначала кэш AvatarStore,
        // затем загрузка по URL (photo) и буква-фолбэк, если картинки нет.
        bindAppPhoto(v, app, m, title)

        // Иконка запуска.
        val action = v.findViewById<ImageView>(R.id.actionIcon)
        action.setImageResource(R.drawable.ic_open_outline)
        action.setColorFilter(getColor(R.color.hg_cat_text))
        action.contentDescription = getString(R.string.cta_run)
        action.setOnClickListener { open(app) }

        // Виджет на главный экран: плюс/сетка (активно — акцентом).
        // Слот в item_bot_catalog по умолчанию gone (каталог его не показывает),
        // поэтому здесь его явно включаем.
        val widgetIcon = v.findViewById<ImageView>(R.id.widgetIcon)
        WidgetRegistry.loadCached(this)
        val attachedWidgetId = WidgetRegistry.widgetForMiniapp(app.id)?.id
        if (attachedWidgetId == null) {
            // У приложения нет опубликованного виджета в API — слот скрыт.
            widgetIcon.visibility = View.GONE
        } else {
            widgetIcon.visibility = View.VISIBLE
            val onHome = MiniAppWidgets.isWidgetVisible(this, attachedWidgetId)
            widgetIcon.setImageResource(if (onHome) R.drawable.ic_widget_on else R.drawable.ic_widget_add)
            widgetIcon.setColorFilter(getColor(if (onHome) R.color.hg_cat_link else R.color.hg_cat_text_muted))
            widgetIcon.contentDescription =
                getString(if (onHome) R.string.miniapp_widgets_remove else R.string.miniapp_widgets_add)
            com.haligali.messenger.util.PressScale.attach(widgetIcon)
            widgetIcon.setOnClickListener {
                com.haligali.messenger.util.UiHaptics.longPress(it)
                if (MiniAppWidgets.isWidgetVisible(this, attachedWidgetId)) {
                    MiniAppWidgets.removeWidget(this, attachedWidgetId)
                } else {
                    MiniAppWidgets.addWidget(this, attachedWidgetId)
                }
                render()
            }
        }

        // Красная корзина: удалить приложение (с подтверждением).
        val delete = v.findViewById<ImageView>(R.id.deleteIcon)
        delete.visibility = View.VISIBLE
        delete.setColorFilter(getColor(R.color.hg_cat_text_muted))
        delete.contentDescription = getString(R.string.remove)
        com.haligali.messenger.util.PressScale.attach(delete)
        delete.setOnClickListener {
            com.haligali.messenger.util.UiHaptics.longPress(it)
            confirmRemove(app, title)
        }

        // Тап по карточке — открыть приложение.
        v.setOnClickListener { open(app) }
        return v
    }

    /**
     * Фото приложения в квадратной иконке карточки — тот же источник, что в каталоге.
     *
     * Сначала берём готовое фото из кэша `AvatarStore` (ключ `"<id>@localhost"` —
     * именно так кэширует каталог), иначе грузим по URL из манифеста
     * (`photo`, иначе первый скриншот, иначе `icon`-ссылка). Пока картинки нет —
     * буква-фолбэк.
     */
    private fun bindAppPhoto(v: View, app: MiniApp, m: MiniAppManifest?, title: String) {
        val photo = v.findViewById<ImageView>(R.id.avatarPhoto)
        val letter = v.findViewById<TextView>(R.id.avatar)
        letter.text = title.take(1).uppercase(Locale.getDefault())
        AvatarPalette.apply(letter, this, app.id)

        // Ключ кэша как у каталога: мини-приложения хранят аватар по "<name>@localhost".
        val cacheKey = app.id + "@localhost"

        // 1) Готовый кэш — показываем сразу, без сети.
        val cached: Bitmap? = AvatarStore.load(this, cacheKey)
        if (cached != null) {
            if (!AvatarStore.setImage(photo, this, cacheKey)) photo.setImageBitmap(cached)
            photo.visibility = View.VISIBLE
            photo.clipToOutline = true
            letter.visibility = View.GONE
            return
        }

        // 2) Ссылка на картинку из манифеста (photo → первый скриншот → icon-URL).
        val url = appPhotoUrl(m)
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            photo.visibility = View.GONE
            letter.visibility = View.VISIBLE
            return
        }

        // 3) Загружаем картинку в фоне и кэшируем — как в каталоге (bindBotRow).
        photo.visibility = View.GONE
        letter.visibility = View.VISIBLE
        photo.tag = url
        Thread {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    conn.connectTimeout = 7000
                    conn.readTimeout = 10000
                    conn.connect()
                    if (conn.responseCode == 200) {
                        val bytes: ByteArray = conn.inputStream.use { input ->
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                total += n
                                if (total > 1024 * 1024) break // защита от больших файлов
                            }
                            out.toByteArray()
                        }
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            // Кэшируем как каталог: при следующем открытии картинка сразу из кэша.
                            AvatarStore.save(this, cacheKey, bytes)
                            runOnUiThread {
                                if (photo.tag != url) return@runOnUiThread
                                photo.setImageBitmap(bmp)
                                photo.visibility = View.VISIBLE
                                photo.clipToOutline = true
                                letter.visibility = View.GONE
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                // Сеть недоступна — остаётся буква-фолбэк.
            }
        }.start()
    }

    /**
     * Ссылка на картинку приложения (та же логика, что в каталоге).
     *
     * Порядок: явное `photo` → первый скриншот (у многих приложений логотипа нет,
     * но есть скриншоты) → `icon`, если это http-ссылка. Пустая строка — нет картинки.
     */
    private fun appPhotoUrl(m: MiniAppManifest?): String {
        val photo = m?.photo?.trim().orEmpty()
        if (photo.startsWith("http://") || photo.startsWith("https://")) return photo
        val shot = m?.screenshots?.firstOrNull {
            it.trim().startsWith("http://") || it.trim().startsWith("https://")
        }?.trim().orEmpty()
        if (shot.isNotEmpty()) return shot
        val icon = m?.icon?.trim().orEmpty()
        if (icon.startsWith("http://") || icon.startsWith("https://")) return icon
        return ""
    }

    /** Пилюля категории внизу карточки (тот же вид, что в каталоге). */
    private fun categoryPill(label: String): TextView {
        val pill = TextView(this)
        pill.text = label
        pill.background = getDrawable(R.drawable.bg_pill_cat_dark)
        pill.setTextColor(getColor(R.color.hg_cat_text_muted))
        pill.textSize = 11f
        pill.isSingleLine = true
        pill.includeFontPadding = false
        val pad = (6 * resources.displayMetrics.density).toInt()
        pill.setPadding(pad, pad, pad, pad)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, pad, 0)
        pill.layoutParams = lp
        return pill
    }

    private fun open(app: MiniApp) {
        MiniAppRegistry.open(this, app.id)
    }

    /** Подтверждение удаления: убираем локально и на сервере, затем перерисовываем. */
    private fun confirmRemove(app: MiniApp, title: String) {
        val dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
            .setTitle(R.string.catalog_delete_app_title)
            .setMessage(getString(R.string.catalog_delete_app_message, title))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                com.haligali.messenger.util.UiHaptics.confirm(window.decorView)
                MiniAppRegistry.uninstall(this, app.id)
                CatalogApi.uninstall(this, app.id) { _, _ -> }
                // Удалённое приложение не должно оставаться виджетом на главном экране.
                MiniAppWidgets.removeWidgetQuietly(this, app.id)
                Toast.makeText(this, R.string.catalog_app_deleted, Toast.LENGTH_SHORT).show()
                render()
            }
            .create()
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg)
    }

    /** Человекочитаемое имя категории (как в каталоге). */
    private fun categoryLabel(raw: String): String {
        val c = raw.trim()
        if (c.isEmpty()) return ""
        return when (c.lowercase(Locale.ROOT)) {
            "utilities" -> getString(R.string.category_utilities)
            "finance" -> getString(R.string.category_finance)
            "infrastructure" -> getString(R.string.category_infrastructure)
            "entertainment" -> getString(R.string.category_entertainment)
            "productivity" -> getString(R.string.category_productivity)
            "education" -> getString(R.string.category_education)
            "games" -> getString(R.string.category_games)
            else -> c
        }
    }

    /** GET /api/v1/catalog?installed=true: серверные установки пользователя -> локальные prefs, перерисовка. */
    private fun syncInstalledWithServer() {
        Thread {
            val toInstall = mutableListOf<String>()
            try {
                val userId = try {
                    com.haligali.messenger.XmppManager.get(applicationContext).ownBareJid()
                } catch (_: Throwable) { "" }
                val initData = if (userId.isNotEmpty()) {
                    "auth_date=${System.currentTimeMillis() / 1000}&chat=&query_id=${UUID.randomUUID()}&user=${URLEncoder.encode(userId, "UTF-8")}"
                } else ""
                val url = URL(
                    "https://hydrachat.online/api/v1/catalog?installed=true" +
                        (if (initData.isNotEmpty()) "&initData=" + URLEncoder.encode(initData, "UTF-8") else "")
                )
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 12000
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = org.json.JSONObject(text)
                    val arr = o.optJSONArray("items") ?: org.json.JSONArray()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optString("id")
                        if (id.isNotEmpty()) toInstall.add(id)
                    }
                }
            } catch (_: Throwable) {}
            // Слияние с локальным набором: сервер добавляет, никогда не удаляем локально.
            for (id in toInstall) {
                MiniAppRegistry.install(this@MyMiniAppsActivity, id)
            }
            runOnUiThread { render() }
        }.start()
    }
}
