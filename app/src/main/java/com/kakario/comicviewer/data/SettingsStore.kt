package com.kakario.comicviewer.data

import android.content.Context

/** 화면 테마: 시스템 설정을 따르거나, 항상 밝게 / 항상 어둡게. */
enum class ThemeMode(val label: String) {
    SYSTEM("시스템 설정 따르기"),
    LIGHT("밝게 (흰색)"),
    DARK("어둡게 (검은색)"),
}

/** 뷰어에서 한 화면에 보여줄 페이지 수. */
enum class PageLayout(val label: String, val short: String) {
    SINGLE("한 장씩 보기", "한 장"),
    DOUBLE("두 장씩 보기 (책처럼 펼쳐서)", "두 장"),
    AUTO("자동 (가로 화면·펼친 폴더블이면 두 장)", "자동"),
}

/** 책장 정렬 기준. */
enum class SortKey(val label: String, val ascLabel: String, val descLabel: String) {
    NAME("이름", "가 → 하 (1권부터)", "하 → 가"),
    DATE("날짜·시간", "오래된 순", "최신 순"),
    SIZE("크기", "작은 순", "큰 순"),
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var themeMode: ThemeMode
        get() = prefs.getString("theme", null)
            ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
            ?: ThemeMode.SYSTEM
        set(value) {
            prefs.edit().putString("theme", value.name).apply()
        }

    /** 책장에서 한 줄에 보여줄 표지 개수 (2~6). */
    var gridColumns: Int
        get() = prefs.getInt("grid_columns", 3).coerceIn(2, 6)
        set(value) {
            prefs.edit().putInt("grid_columns", value.coerceIn(2, 6)).apply()
        }

    /** 넘기는 방향: true면 오른쪽→왼쪽 (일본 만화식). */
    var rightToLeft: Boolean
        get() = prefs.getBoolean("rtl", false)
        set(value) {
            prefs.edit().putBoolean("rtl", value).apply()
        }

    var pageLayout: PageLayout
        get() = prefs.getString("page_layout", null)
            ?.let { name -> PageLayout.entries.firstOrNull { it.name == name } }
            ?: PageLayout.AUTO
        set(value) {
            prefs.edit().putString("page_layout", value.name).apply()
        }

    /** 보는 중 화면 아래에 시간·남은 페이지를 흐리게 표시. */
    var showInfoBar: Boolean
        get() = prefs.getBoolean("info_bar", true)
        set(value) {
            prefs.edit().putBoolean("info_bar", value).apply()
        }

    /** 볼륨 버튼으로 페이지 넘기기 (페이지 터너 키는 항상 동작). */
    var volumeKeys: Boolean
        get() = prefs.getBoolean("volume_keys", true)
        set(value) {
            prefs.edit().putBoolean("volume_keys", value).apply()
        }

    /** 만화 볼 때 FTP 동시 연결 수 (1~4). */
    var ftpConnections: Int
        get() = prefs.getInt("ftp_connections", 3).coerceIn(1, 4)
        set(value) {
            prefs.edit().putInt("ftp_connections", value.coerceIn(1, 4)).apply()
        }

    /** 미리 받아둘 페이지 수 (2~12). */
    var prefetchPages: Int
        get() = prefs.getInt("prefetch_pages", 6).coerceIn(2, 12)
        set(value) {
            prefs.edit().putInt("prefetch_pages", value.coerceIn(2, 12)).apply()
        }

    /** 페이지 넘길 때 옆으로 미끄러지는 효과 (false면 효과 없이 바로 바뀜). */
    var slideAnimation: Boolean
        get() = prefs.getBoolean("slide_animation", true)
        set(value) {
            prefs.edit().putBoolean("slide_animation", value).apply()
        }

    /** 화면 가운데 두 번 탭으로 확대 (기본 꺼짐 — 켜면 가운데 탭 메뉴가 약간 늦게 뜸). */
    /** 모자이크·검은띠 검사: 0 = 끄기, 1 = 빠르게(40쪽 골라서, 기본), 2 = 꼼꼼히(전체 쪽) */
    var censorScan: Int
        // 전체 쪽 검사가 너무 느려 기본을 '빠르게'로 바꿈 (전에 끈 사람은 그대로 꺼짐)
        get() = prefs.getInt("censor_scan_v2", if (prefs.getInt("censor_scan", 1) == 0) 0 else 1)
        set(value) {
            prefs.edit().putInt("censor_scan_v2", value).apply()
        }

    /** 모자이크 딱지 위치: 0 = 오른쪽 위, 1 = 왼쪽 위, 2 = 왼쪽 아래 */
    var censorBadgeCorner: Int
        get() = prefs.getInt("censor_badge_corner", 0)
        set(value) {
            prefs.edit().putInt("censor_badge_corner", value).apply()
        }

    var doubleTapZoom: Boolean
        get() = prefs.getBoolean("double_tap_zoom", false)
        set(value) {
            prefs.edit().putBoolean("double_tap_zoom", value).apply()
        }

    var sortKey: SortKey
        get() = prefs.getString("sort_key", null)
            ?.let { n -> SortKey.entries.firstOrNull { it.name == n } } ?: SortKey.NAME
        set(value) {
            prefs.edit().putString("sort_key", value.name).apply()
        }

    var sortAscending: Boolean
        get() = prefs.getBoolean("sort_asc", true)
        set(value) {
            prefs.edit().putBoolean("sort_asc", value).apply()
        }

    /** 폴더를 위에(true) / 아래에(false) */
    var foldersFirst: Boolean
        get() = prefs.getBoolean("folders_first", true)
        set(value) {
            prefs.edit().putBoolean("folders_first", value).apply()
        }
}
