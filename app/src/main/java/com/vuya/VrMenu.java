package com.vuya;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

/**
 * The in-VR user interface, styled after a desktop file manager: toolbar with address bar,
 * a sidebar listing the media servers, a thumbnail grid, and a status bar. During playback it
 * becomes the playback overlay. Everything runs on the menu thread (see MainActivity); native
 * player calls are queued for the VR thread.
 */
final class VrMenu {
    private static final String TAG = "Vuya.Menu";

    // Panel pixels (must match kPanelPixelsWide/High in renderer.h). The window (and the playback
    // bar) fill the top H rows; the info pane with the clock and battery sits below them.
    private static final int W = 2048, H = 1280, PANEL_H = 1376;
    private static final RectF INFO_PANE = new RectF(W / 2f - 190, H + 12, W / 2f + 190, PANEL_H - 8);
    // Next to it while the library is open over a playing video: back to that video.
    private static final RectF RETURN_PANE = new RectF(INFO_PANE.left - 20 - 620, INFO_PANE.top, INFO_PANE.left - 20,
            INFO_PANE.bottom);

    // Window layout.
    private static final float TOOLBAR_H = 120, STATUS_H = 76, SIDEBAR_W = 440;
    private static final RectF WINDOW_RECT = new RectF(0, 0, W, H);
    private static final RectF BACK_BUTTON = new RectF(28, 24, 100, 96);
    private static final RectF REFRESH_BUTTON = new RectF(116, 24, 188, 96);
    private static final RectF ADDRESS = new RectF(212, 26, W - 994, 94);
    private static final RectF SEARCH_FIELD = new RectF(W - 974, 26, W - 554, 94);
    private static final RectF SORT_BUTTON = new RectF(W - 534, 26, W - 204, 94);
    private static final RectF ORDER_BUTTON = new RectF(W - 188, 24, W - 116, 96);
    private static final RectF RECENTER_BUTTON = new RectF(W - 104, 24, W - 32, 96);
    // Sidebar: "Library" section with History and local storage, then the "Network" section with the
    // servers below it.
    private static final float LIBRARY_ROW_Y0 = 198, SIDEBAR_ROW_H = 84;
    private static final RectF RESCAN_ROW = new RectF(16, H - STATUS_H - 100, SIDEBAR_W - 16, H - STATUS_H - 20);
    private static final RectF ADD_SERVER_ROW = new RectF(16, H - STATUS_H - 184, SIDEBAR_W - 16, H - STATUS_H - 104);

    // Grid layout.
    private static final float CONTENT_L = SIDEBAR_W + 24, CONTENT_T = TOOLBAR_H + 20;
    private static final float CONTENT_R = W - 40, CONTENT_B = H - STATUS_H - 8;
    private static final int COLUMNS = 5;
    private static final float GAP = 14;
    private static final float TILE_W = (CONTENT_R - CONTENT_L - GAP * (COLUMNS - 1)) / COLUMNS;
    private static final float TILE_PAD = 12;
    private static final float THUMB_H = (TILE_W - 2 * TILE_PAD) * 9 / 16;
    private static final float TILE_H = TILE_PAD + THUMB_H + 112;
    private static final float ROW_PITCH = TILE_H + GAP;
    private static final float VIEWPORT_H = CONTENT_B - CONTENT_T;
    private static final RectF SCROLL_TRACK = new RectF(W - 32, CONTENT_T, W - 14, CONTENT_B);
    private static final float SCROLL_THUMB_MIN = 80;

    // Scrolling: touchpad travel (in pad fractions) before the grid starts to follow the finger,
    // grid pixels per full pad length, fling distance per unit of release velocity, and easing.
    private static final float SCROLL_SLOP = 0.08f;  // matches kTapMaxMove in main.cpp
    private static final float SCROLL_PIXELS_PER_PAD = 1400;
    private static final float FLING_SECONDS = 0.35f;
    private static final float SCROLL_EASE = 0.3f;
    private static final long FRAME_MS = 16;
    private static final long THUMBNAIL_REDRAW_MS = 250;

    // Hover targets besides grid indices.
    private static final int TARGET_NONE = -1;
    private static final int TARGET_SIDEBAR = 10000;  // + server index
    private static final int TARGET_BACK = 20000, TARGET_REFRESH = 20001, TARGET_RESCAN = 20002;
    private static final int TARGET_SORT = 20003, TARGET_ORDER = 20004, TARGET_SCROLLBAR = 20005;
    private static final int TARGET_RECENTER = 20006, TARGET_SEARCH = 20007;
    private static final int TARGET_PLACE = 80000;  // + library place index
    private static final int TARGET_RETURN = 20011;
    private static final int TARGET_ADD_SERVER = 20009, TARGET_SIGN_IN = 20010;
    private static final int TARGET_SERVER_EDIT = 70000;  // + server index
    private static final int TARGET_FORM_FIELD = 60000;   // + field index
    private static final int TARGET_FORM_SAVE = 60100, TARGET_FORM_CANCEL = 60101, TARGET_FORM_REMOVE = 60102;
    private static final int TARGET_FORM_SMB = 60103, TARGET_FORM_NFS = 60104;
    private static final float FORM_BOX_RIGHT = W / 2f + 600;
    private static final int TARGET_KEY = 50000;  // + key index
    private static final int TARGET_POPUP = 30000;  // + option index
    private static final int TARGET_CRUMB = 40000;  // + stack level

    // Popup menus and breadcrumbs.
    private static final float POPUP_ROW_H = 84, POPUP_MIN_W = 640;
    private static final float CRUMB_PAD = 12, CRUMB_SEPARATOR = 44;

    // Playback overlay layout.
    // Control bar: title row, button row, then the seek bar with elapsed / total time either side.
    private static final RectF BAR = new RectF(124, 990, W - 124, H - 24);
    private static final float TITLE_BASELINE = 1042;
    private static final float BUTTON_TOP = 1066, BUTTON_BOTTOM = 1156;
    private static final RectF SEEK = new RectF(BAR.left + 190, 1196, BAR.right - 190, 1222);
    private static final float TIME_BASELINE = 1218;
    // Round buttons floating above the bar, and the vertical volume popup above the volume button.
    private static final float ROUND_BUTTON_RADIUS = 52, ROUND_BUTTON_Y = BAR.top - 30 - ROUND_BUTTON_RADIUS;
    // Bar buttons: volume and tracks on the left, transport centered like other players, settings
    // on the right. Library, recenter and stop are round buttons of their own above the bar.
    private static final int BUTTON_BACK = 0, BUTTON_PLAY = 1, BUTTON_FORWARD = 2, BUTTON_PREVIOUS = 3,
            BUTTON_NEXT = 4, BUTTON_VOLUME = 5, BUTTON_TRACKS = 6, BUTTON_SETTINGS = 7, BUTTON_LIBRARY = 8,
            BUTTON_RECENTER = 9, BUTTON_STOP = 10, BUTTON_COUNT = 11;
    private static final RectF[] BUTTONS = buttonRects();
    private static final long RECENTER_DELAY_MS = 2000;
    private static final int HOVER_SEEK = 100, HOVER_SLIDER = 101, HOVER_SLIDER_BUTTON = 102, HOVER_RESUME = 103,
            HOVER_RESTART = 104;

    // Resume offer shown when a partly watched video starts again.
    private static final long RESUME_OFFER_MS = 8000;
    private static final long POSITION_SAVE_MS = 5000;
    private static final RectF RESUME_BOX = new RectF(W / 2f - 380, 470, W / 2f + 380, 760);
    private static final RectF RESUME_BUTTON = new RectF(RESUME_BOX.left + 40, 640, RESUME_BOX.centerX() - 12, 724);
    private static final RectF RESTART_BUTTON = new RectF(RESUME_BOX.centerX() + 12, 640, RESUME_BOX.right - 40, 724);
    private static final long OVERLAY_TIMEOUT_MS = 5000;
    private static final int SWIPE_SEEK_SECONDS = 15;
    private static final long SEEK_OSD_MS = 1200;
    private static final float SEEK_OSD_RADIUS = 130;

    // Colors (dark file-manager theme).
    // visionOS-like "glass": translucent fills. Native code shows a blurred view of the scene
    // behind wherever the panel is not fully transparent, so lower alpha = clearer glass.
    private static final int WINDOW = Color.argb(105, 96, 96, 108);       // window / bar glass
    private static final int SIDEBAR = Color.argb(45, 0, 0, 0);           // darker inset pane
    private static final int FIELD = Color.argb(34, 255, 255, 255);       // pills on glass
    private static final int BORDER = Color.argb(46, 255, 255, 255);
    private static final int ACCENT = Color.argb(235, 255, 255, 255);     // selection, progress
    private static final int HOVER_FILL = Color.argb(58, 255, 255, 255);  // hover glow
    private static final int RAISED = Color.argb(150, 130, 130, 145);     // lifted element glass
    private static final int MENU = Color.argb(175, 70, 70, 80);          // popups, tooltips
    private static final int TEXT = Color.rgb(250, 250, 252);
    private static final int MUTED = Color.argb(160, 255, 255, 255);
    private static final int PLACEHOLDER = Color.argb(40, 255, 255, 255);
    private static final int BUTTON = Color.argb(30, 255, 255, 255);
    private static final float WINDOW_RADIUS = 60, TILE_RADIUS = 28;

    private static int levelCount;  // menu thread

    private static final class Level {
        final int id = ++levelCount;  // small and positive, for lift ids
        final String title;
        final Entry.Loader loader;
        List<Entry> items = Collections.emptyList();  // everything, sorted
        List<Entry> shown = Collections.emptyList();  // items matching the search query
        String query = "";
        boolean keepOrder;  // shown as loaded (history: most recent first), not sorted
        boolean loading;
        String error;
        float scroll;        // grid pixels scrolled
        float scrollTarget;  // where the eased scroll is heading

        Level(String title, Entry.Loader loader) {
            this.title = title;
            this.loader = loader;
        }
    }

    private final MainActivity activity;
    private final Handler handler;
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Thumbnails thumbnails;
    private final Icons icons;
    private final ViewModes viewModes;
    private final Positions positions;
    private final SharedPreferences settings;
    private int tilt;  // degrees
    // Flat screen shape (indices into SCREEN_*), what happens when a video ends, and playback speed
    // (index into SPEEDS); speed lasts for the session. Audio delay is per video.
    private int screenSize, screenDistance, screenCurve;
    private int fisheyeFov;  // index into FISHEYE_FOVS
    private int endAction;
    private int speedIndex = SPEED_NORMAL;
    private int audioDelayMs;
    private final SharedPreferences audioDelays;
    private final History history;
    private final Entry historyPlace;  // sidebar "place" for the history list
    private int rootScan;  // counts network rescans, so late discovery results can tell they are stale
    private List<Entry> places = new ArrayList<>();  // Library section: history, then local storage volumes
    private final File configFile;
    private Surface surface;
    private boolean drawPosted;

    private enum Sort {
        NAME("Name"), DATE("Date"), SIZE("Size"), DURATION("Duration");

        final String label;

        Sort(String label) {
            this.label = label;
        }
    }

    /** A list of choices opened from a button; modal while open. */
    private static final class Popup {
        final RectF anchor;
        final boolean above;
        final String[] labels;
        final String[] icons;  // may be null
        final int selected;
        final IntConsumer onPick;

        Popup(RectF anchor, boolean above, String[] labels, String[] icons, int selected, IntConsumer onPick) {
            this.anchor = anchor;
            this.above = above;
            this.labels = labels;
            this.icons = icons;
            this.selected = selected;
            this.onPick = onPick;
        }

        RectF frame() {
            final float width = Math.max(anchor.width(), POPUP_MIN_W);
            final float left = Math.max(16, Math.min(W - 16 - width, anchor.left));
            final float height = labels.length * POPUP_ROW_H + 16;
            final float top = above ? anchor.top - 12 - height : anchor.bottom + 12;
            return new RectF(left, top, left + width, top + height);
        }

        RectF row(int index) {
            final RectF frame = frame();
            final float top = frame.top + 8 + index * POPUP_ROW_H;
            return new RectF(frame.left + 8, top, frame.right - 8, top + POPUP_ROW_H);
        }
    }

    /** One clickable segment of the address bar path. */
    private static final class Crumb {
        final int level;
        final String text;
        final RectF rect;

        Crumb(int level, String text, RectF rect) {
            this.level = level;
            this.text = text;
            this.rect = rect;
        }
    }

    // On-panel keyboard for the search field and the server form (no system keyboard exists inside
    // VR). Character keys come first; Shift and the symbols key switch what they type.
    private static final String[] KEY_ROWS = {"1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private static final String[] SYMBOL_ROWS = {"1234567890", "@#$%&*-_+=", "()[]{}/\\|", ".,:;!?'"};
    private static final String KEY_DELETE = "Delete", KEY_SPACE = "Space", KEY_CLEAR = "Clear", KEY_DONE = "Done";
    private static final String KEY_SHIFT = "Shift", KEY_SYMBOLS = "#+=", KEY_LETTERS = "abc";
    private static final List<String> KEY_LABELS = new ArrayList<>();
    private static final List<RectF> KEY_RECTS = new ArrayList<>();
    private static final int CHARACTER_KEYS;
    private static final RectF KEYBOARD;
    // Shows the field being typed into (server form) just above the keyboard.
    private static final RectF EDIT_BOX;

    static {
        final float key = 112, gap = 12, pitch = key + gap;
        final float width = 10 * pitch - gap;
        final float left = (W - width) / 2, top = H - STATUS_H - 5 * pitch - 40;
        final StringBuilder symbols = new StringBuilder();
        for (String row : SYMBOL_ROWS) symbols.append(row);
        for (int row = 0; row < KEY_ROWS.length; row++) {
            final String keys = KEY_ROWS[row];
            final float rowLeft = left + (10 - keys.length()) * pitch / 2;
            for (int i = 0; i < keys.length(); i++) {
                KEY_LABELS.add(String.valueOf(keys.charAt(i)));
                KEY_RECTS.add(new RectF(rowLeft + i * pitch, top + row * pitch, rowLeft + i * pitch + key, top + row * pitch + key));
            }
        }
        CHARACTER_KEYS = KEY_LABELS.size();
        // Shift and Delete either side of the last letter row; Clear, symbols, Space, "." and Done
        // along the bottom.
        final RectF lastLetter = KEY_RECTS.get(KEY_RECTS.size() - 1);
        KEY_LABELS.add(KEY_SHIFT);
        KEY_RECTS.add(new RectF(left, lastLetter.top, left + 1.5f * pitch - gap, lastLetter.bottom));
        KEY_LABELS.add(KEY_DELETE);
        KEY_RECTS.add(new RectF(lastLetter.right + gap, lastLetter.top, left + width, lastLetter.bottom));
        final float bottomTop = top + 4 * pitch;
        final float[] widths = {1.5f, 1.5f, 4, 1, 2};
        final String[] labels = {KEY_CLEAR, KEY_SYMBOLS, KEY_SPACE, ".", KEY_DONE};
        float x = left;
        for (int i = 0; i < labels.length; i++) {
            KEY_LABELS.add(labels[i]);
            KEY_RECTS.add(new RectF(x, bottomTop, x + widths[i] * pitch - gap, bottomTop + key));
            x += widths[i] * pitch;
        }
        KEYBOARD = new RectF(left - 30, top - 30, left + width + 30, bottomTop + key + 30);
        EDIT_BOX = new RectF(KEYBOARD.left, KEYBOARD.top - 124, KEYBOARD.right, KEYBOARD.top - 20);
        if (symbols.length() != CHARACTER_KEYS) throw new AssertionError("symbol rows must match the letter rows");
    }

    private boolean keyboardShift, keyboardSymbols;

    // Server form: add or edit an SMB or NFS server without leaving VR. NFS uses only the first
    // three fields, the third being the export path.
    private static final String[] FORM_FIELDS = {"Name", "Host", "Share", "User", "Password", "Domain"};
    private static final int NFS_FIELDS = 3;
    private static final String NFS_EXPORT_LABEL = "Export", NFS_EXPORT_HINT = "Path on the server, e.g. /volume1/video";
    // SMB / NFS switch next to the title of a new server.
    private static final RectF FORM_TYPE_SMB = new RectF(FORM_BOX_RIGHT - 330, 190, FORM_BOX_RIGHT - 190, 254);
    private static final RectF FORM_TYPE_NFS = new RectF(FORM_BOX_RIGHT - 180, 190, FORM_BOX_RIGHT - 40, 254);
    private static final String[] FORM_HINTS = {"Shown in the sidebar", "IP address or host name",
            "Empty: choose from the server's shares", "Empty: connect as guest", "", "Usually empty"};
    private static final RectF FORM_BOX = new RectF(W / 2f - 600, 150, FORM_BOX_RIGHT, 1060);
    private static final float FORM_ROW_TOP = 300, FORM_ROW_H = 100, FORM_LABEL_W = 260;
    private static final RectF FORM_SAVE = new RectF(FORM_BOX.right - 330, 930, FORM_BOX.right - 50, 1014);
    private static final RectF FORM_CANCEL = new RectF(FORM_BOX.right - 590, 930, FORM_BOX.right - 350, 1014);
    private static final RectF FORM_REMOVE = new RectF(FORM_BOX.left + 50, 930, FORM_BOX.left + 290, 1014);
    // Under the error message of a server that could not be opened.
    private static final RectF SIGN_IN_BUTTON = new RectF((CONTENT_L + CONTENT_R) / 2 - 220, (CONTENT_T + CONTENT_B) / 2 + 130,
            (CONTENT_L + CONTENT_R) / 2 + 220, (CONTENT_T + CONTENT_B) / 2 + 214);

    private static final class ServerForm {
        final Smb.Server original;  // the saved server being edited, or the starting point for a new one
        final String[] values = new String[FORM_FIELDS.length];
        boolean nfs;
        String error;
        boolean busy;  // connecting or saving

        ServerForm(Smb.Server server) {
            original = server;
            values[0] = server.name;
            values[1] = server.host;
            values[2] = server.share;
            values[3] = server.user;
            values[4] = server.password;
            values[5] = server.domain;
            nfs = server.nfs;
            if (nfs) values[2] = "/" + server.share;
        }

        int fieldCount() {
            return nfs ? NFS_FIELDS : FORM_FIELDS.length;
        }

        String label(int index) {
            return nfs && index == 2 ? NFS_EXPORT_LABEL : FORM_FIELDS[index];
        }

        Smb.Server toServer() {
            final Smb.Server server = new Smb.Server();
            server.host = values[1].trim();
            server.name = values[0].trim().isEmpty() ? server.host : values[0].trim();
            server.share = values[2].trim();
            server.user = values[3].trim();
            server.password = values[4];
            server.domain = values[5].trim();
            server.nfs = nfs;
            if (nfs) server.user = server.password = server.domain = "";
            server.saved = true;
            return server;
        }

        static RectF field(int index) {
            final float top = FORM_ROW_TOP + index * FORM_ROW_H;
            return new RectF(FORM_BOX.left + 50 + FORM_LABEL_W, top, FORM_BOX.right - 50, top + FORM_ROW_H - 18);
        }
    }

    private ServerForm form;
    private int formField = -1;  // field the keyboard types into; -1 types into the search field

    private boolean keyboardOpen;

    private final List<Level> stack = new ArrayList<>();
    private Popup popup;
    private Sort sort = Sort.NAME;
    private boolean descending;
    private boolean resortPosted;

    // Touch scrolling and scrollbar dragging state.
    private boolean animating;
    private float touchTravel;
    private boolean touchScrolling;
    private final ArrayDeque<float[]> flingSamples = new ArrayDeque<>();  // {uptime ms, pixels}
    private boolean draggingScrollbar;
    private float scrollGrab;
    private Entry currentServer;
    private volatile String rootNotice;
    private int hover = TARGET_NONE;
    private float pointerX = -1, pointerY = -1;

    private boolean playing;
    private boolean library;      // media browser open on top of the playing video
    private long recenterAt;      // uptime when a pending recenter happens; 0 if none
    private int session;
    private String playingTitle;
    private Entry playingEntry;
    private List<Entry> playlist = Collections.emptyList();  // videos of the folder playback started in
    // Vertical slider popups above bar buttons: the volume (with mute), and the tilt (with level).
    private static final int SLIDER_NONE = 0, SLIDER_VOLUME = 1, SLIDER_TILT = 2;
    private int slider = SLIDER_NONE;  // which one is open
    private long seekOsdUntil;   // swipe-seek indicator visible until this uptime
    private double resumeAt = -1;    // saved position offered for the playing video; -1 if none
    private long resumeOfferUntil;   // 0 until the offer is shown (once playback has started)
    private long lastPositionSave;
    private long overlayFadeUntil;  // the control bar is still fading out until this uptime
    private int seekOsdTotal;    // seconds sought by the current run of swipes
    private boolean draggingSlider;
    private int volumeBeforeMute = -1;
    private final AudioManager audio;
    private final java.text.DateFormat timeFormat;  // the phone's 12 / 24 hour setting
    private int batteryPercent = -1;  // -1 until known
    private boolean charging;
    private long batteryCheckedAt;
    private int lastMinute = -1;
    private boolean thumbnailRedrawPosted;
    private Surface subtitleSurface;

    // Hover lift: the hovered element is also drawn into a strip below the visible panel area (same
    // surface, so its pixels always arrive with the panel); native code shows that copy raised
    // toward the viewer while the panel shows a shadow in its place. Two slots let one element
    // settle back down while the next rises.
    private static final int LIFT_SIZE = 512;  // must match kLiftPixels in renderer.h
    private static final int LIFT_SLOTS = 2;   // must match kLiftSlots
    private static final float LIFT_PAD = 16;
    // How long a released element takes to sink back. Meanwhile the panel already draws it in its
    // place again (no shadow), under the sinking copy, which looks the same.
    private static final long SETTLE_MS = 320;
    private static final long PANEL_FADE_MS = 250; // native fade-out (~140 ms) plus margin

    private static final class LiftSlot {
        int id = -1;  // element identity (see liftId); -1 when empty
        int target;
        boolean raised;
        long settleStart;
    }

    private final LiftSlot[] liftSlots = {new LiftSlot(), new LiftSlot()};

    // Tooltips appear after the pointer rests on something for a moment.
    private static final long TOOLTIP_DELAY_MS = 500;
    private int tooltipTarget = TARGET_NONE;
    private long hoverSince;
    private boolean opening;
    private String playError;
    private boolean overlay;
    private long overlayActivity;
    private int lastSecond = -1;
    private int lastState = MainActivity.STATE_NONE;
    private boolean lastPaused;
    private boolean lastReconnecting;
    private static final long NOTICE_MS = 8000;
    private String notice;
    private long noticeUntil;
    private int lastMode = -1;

    private final TextPaint addressPaint = textPaint(34, TEXT);
    private final TextPaint sidebarPaint = textPaint(32, TEXT);
    private final TextPaint headerPaint = textPaint(26, MUTED);
    private final TextPaint tilePaint = textPaint(28, TEXT);
    private final TextPaint detailPaint = textPaint(23, MUTED);
    private final TextPaint statusPaint = textPaint(26, MUTED);
    private final TextPaint messagePaint = textPaint(36, TEXT);
    private final TextPaint badgePaint = textPaint(22, Color.BLACK);
    private final TextPaint buttonPaint = textPaint(30, TEXT);
    private final TextPaint subtitlePaint = textPaint(64, Color.WHITE);
    private final TextPaint tooltipPaint = textPaint(26, TEXT);
    private final TextPaint keyPaint = textPaint(40, TEXT);
    private final TextPaint centeredTitlePaint = textPaint(38, TEXT);
    private final TextPaint centeredDetailPaint = textPaint(23, MUTED);
    private final Map<Entry, TileText> tileTexts = new WeakHashMap<>();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbnailPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix thumbnailMatrix = new Matrix();
    private final RectF thumbnailRect = new RectF();
    private final Map<Long, LinearGradient> rimGradients = new HashMap<>();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint dimmedPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);

    VrMenu(MainActivity activity, Handler handler) {
        this.activity = activity;
        this.handler = handler;
        final File dir = activity.getExternalFilesDir(null);
        configFile = new File(dir != null ? dir : activity.getFilesDir(), Smb.CONFIG_NAME);
        icons = new Icons(activity.getAssets());
        viewModes = new ViewModes(activity);
        positions = new Positions(activity);
        settings = activity.getSharedPreferences("settings", Context.MODE_PRIVATE);
        tilt = settings.getInt("tilt", 0);
        final int savedTilt = tilt;
        vr(() -> activity.nativeSetTilt(savedTilt));
        screenSize = clampIndex(settings.getInt("screen_size", 1), SCREEN_WIDTHS.length);
        screenDistance = clampIndex(settings.getInt("screen_distance", 1), SCREEN_DISTANCES.length);
        screenCurve = clampIndex(settings.getInt("screen_curve", 0), SCREEN_CURVES.length);
        fisheyeFov = clampIndex(settings.getInt("fisheye_fov", 0), FISHEYE_FOVS.length);
        endAction = clampIndex(settings.getInt("end_action", END_STOP), END_LABELS.length);
        applyScreen();
        audioDelays = activity.getSharedPreferences("audio_delays", Context.MODE_PRIVATE);
        history = new History(activity, configFile);
        historyPlace = Entry.server("History", history::entries).withLabel("Recently watched videos");
        historyPlace.icon = "view-history";
        places.add(historyPlace);
        audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        timeFormat = android.text.format.DateFormat.getTimeFormat(activity);
        thumbnails = new Thumbnails(activity.getFilesDir(), () -> handler.post(this::onThumbnailLoaded));
        stroke.setStyle(Paint.Style.STROKE);
        rimPaint.setStyle(Paint.Style.STROKE);
        // Rounded medium weight, closer to visionOS's SF Pro than the default regular.
        final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        for (TextPaint paint : new TextPaint[] {addressPaint, sidebarPaint, tilePaint, messagePaint, buttonPaint,
                centeredTitlePaint, tooltipPaint, subtitlePaint}) {
            paint.setTypeface(medium);
        }
        rimPaint.setStrokeWidth(3);
        dimmedPaint.setAlpha(80);
        centeredDetailPaint.setTextAlign(Paint.Align.CENTER);
        centeredTitlePaint.setTextAlign(Paint.Align.CENTER);
        badgePaint.setFakeBoldText(true);
        handler.post(this::reloadRoot);
    }

    void shutdown() {
        io.shutdownNow();
        thumbnails.shutdown();
    }

    void setSurface(Surface surface) {
        this.surface = surface;
        invalidate();
    }

    private void invalidate() {
        if (drawPosted) return;
        drawPosted = true;
        handler.post(this::draw);
    }

    private void vr(Runnable task) {
        activity.runOnVrThread(task);
    }

    // ------------------------------------------------------------------------------------------
    // Navigation

    // ------------------------------------------------------------------------------------------
    // Sorting: folders first, then by the chosen key (unknown values last), then by name.

    private void setSort(Sort newSort, boolean newDescending) {
        sort = newSort;
        descending = newDescending;
        for (Level level : stack) applySort(level);
        scrollTo(top(), 0, true);
    }

    private void applySort(Level level) {
        if (sort == Sort.DURATION) {
            // Durations of SMB videos come from the thumbnail loader; ask for all of them.
            for (Entry entry : level.items) {
                if (entry.kind == Entry.Kind.VIDEO && entry.duration <= 0) thumbnails.get(entry);
            }
        }
        if (!level.keepOrder) {
            final List<Entry> sorted = new ArrayList<>(level.items);
            Collections.sort(sorted, this::compare);
            level.items = sorted;
        }
        refilter(level);
        hover = currentTarget();
        invalidate();
    }

    /** Applies the folder's search query (case-insensitive substring of the name). */
    private void refilter(Level level) {
        if (level.query.isEmpty()) {
            level.shown = level.items;
            return;
        }
        final String query = level.query.toLowerCase(Locale.ROOT);
        final List<Entry> shown = new ArrayList<>();
        for (Entry entry : level.items) if (entry.title.toLowerCase(Locale.ROOT).contains(query)) shown.add(entry);
        level.shown = shown;
    }

    private int compare(Entry a, Entry b) {
        final int group = Boolean.compare(a.kind == Entry.Kind.VIDEO, b.kind == Entry.Kind.VIDEO);
        if (group != 0) return group;
        if (sort != Sort.NAME) {
            final double keyA = sortKey(a), keyB = sortKey(b);  // <= 0 means unknown
            final boolean knownA = keyA > 0, knownB = keyB > 0;
            if (knownA != knownB) return knownA ? -1 : 1;
            if (knownA && keyA != keyB) return descending ? Double.compare(keyB, keyA) : Double.compare(keyA, keyB);
        }
        final int byName = String.CASE_INSENSITIVE_ORDER.compare(a.title, b.title);
        return sort == Sort.NAME && descending ? -byName : byName;
    }

    private double sortKey(Entry entry) {
        switch (sort) {
            case DATE: return entry.date;
            case SIZE: return entry.size;
            case DURATION: return entry.duration;
            default: return 0;
        }
    }

    private void onThumbnailLoaded() {
        // Thumbnails arrive in bursts; a full panel redraw for each competes with the VR frames
        // for the GPU, so gather them into a few redraws per second.
        if (!thumbnailRedrawPosted) {
            thumbnailRedrawPosted = true;
            handler.postDelayed(() -> {
                thumbnailRedrawPosted = false;
                invalidate();
            }, THUMBNAIL_REDRAW_MS);
        }
        // New durations can change the order; re-sort at most a few times per second.
        if (sort == Sort.DURATION && !resortPosted) {
            resortPosted = true;
            handler.postDelayed(() -> {
                resortPosted = false;
                if (!stack.isEmpty()) applySort(top());
            }, 400);
        }
    }

    private void reloadRoot() {
        // SD cards may have come or gone.
        places = new ArrayList<>();
        places.add(historyPlace);
        places.addAll(LocalFiles.volumes(activity));
        stack.clear();
        currentServer = null;
        final int scan = ++rootScan;
        push(new Level("Network", () -> loadRoot(scan)));
    }

    /**
     * DLNA servers and saved SMB servers. SMB discovery runs afterwards and adds what it finds:
     * its NetBIOS scan sends a query to every address of the subnet, and run at the same time it
     * drowned out the DLNA (SSDP) search and its answers.
     */
    private List<Entry> loadRoot(int scan) {
        final List<Entry> entries = new ArrayList<>();
        for (Dlna.Server server : Dlna.discover(2500)) {
            entries.add(Entry.server(server.name, () -> Dlna.browse(server, "0"))
                    .withLabel("DLNA · " + server.controlUrl.getHost()));
        }
        rootNotice = null;
        final List<Smb.Server> saved = new ArrayList<>();
        try {
            saved.addAll(Smb.savedServers(configFile));
            for (Smb.Server server : saved) entries.add(Smb.entry(server));
        } catch (Exception e) {
            Log.e(TAG, "Reading " + configFile, e);
            rootNotice = "servers.json error: " + describe(e);
        }
        io.execute(() -> discoverSmbServers(scan, saved));
        return entries;
    }

    /** SMB servers found on the network that are not saved yet, tried as a guest until signed in. */
    private void discoverSmbServers(int scan, List<Smb.Server> saved) {
        final List<Entry> found = new ArrayList<>();
        try {
            for (SmbDiscovery.Host host : SmbDiscovery.discover(activity, 2500)) {
                boolean known = false;
                for (Smb.Server server : saved) {
                    known |= server.host.equalsIgnoreCase(host.address) || server.host.equalsIgnoreCase(host.name);
                }
                if (known) continue;
                final Smb.Server server = new Smb.Server();
                server.name = host.name;
                server.host = host.address;
                found.add(Smb.entry(server));
            }
        } catch (Exception e) {
            Log.w(TAG, "SMB discovery failed", e);
        }
        if (found.isEmpty()) return;
        handler.post(() -> {
            if (scan != rootScan || stack.isEmpty()) return;  // rescanned meanwhile
            final Level root = root();
            final List<Entry> items = new ArrayList<>(root.items);
            items.addAll(found);
            root.items = items;
            applySort(root);
        });
    }

    /** Whether two sidebar entries are the same server (entries are recreated by a rescan or save). */
    private static boolean sameServer(Entry a, Entry b) {
        if (a == b) return true;
        if (a == null || b == null || a.serverSettings == null || b.serverSettings == null) return false;
        return a.serverSettings.host.equalsIgnoreCase(b.serverSettings.host) && a.serverSettings.share.equalsIgnoreCase(b.serverSettings.share)
                && a.title.equals(b.title);
    }

    private void push(Level level) {
        keyboardOpen = false;
        stack.add(level);
        hover = TARGET_NONE;
        load(level);
    }

    private void load(Level level) {
        level.loading = true;
        level.error = null;
        invalidate();
        io.execute(() -> {
            List<Entry> items = Collections.emptyList();
            String error = null;
            try {
                items = level.loader.load();
            } catch (Exception e) {
                Log.e(TAG, "Loading " + level.title, e);
                error = describe(e);
            }
            final List<Entry> result = items;
            final String failure = error;
            handler.post(() -> {
                level.items = result;
                level.error = failure;
                level.loading = false;
                applySort(level);
                scrollTo(level, level.scrollTarget, true);
            });
        });
    }

    private Level top() {
        return stack.get(stack.size() - 1);
    }

    private Level root() {
        return stack.get(0);
    }

    private void openPlace(Entry place) {
        if (place != historyPlace) {
            open(place);
            return;
        }
        while (stack.size() > 1) stack.remove(stack.size() - 1);
        currentServer = historyPlace;
        final Level level = new Level(historyPlace.title, historyPlace.loader);
        level.keepOrder = true;
        push(level);
    }

    /** Storage permission answered: show local folders again if one is open. */
    void onStorageAccessChanged() {
        if (stack.size() > 1 && places.contains(currentServer)) load(top());
    }

    private static RectF libraryRow(int index) {
        final float top = LIBRARY_ROW_Y0 + index * SIDEBAR_ROW_H;
        return new RectF(16, top, SIDEBAR_W - 16, top + SIDEBAR_ROW_H - 6);
    }

    /** Baseline of the "Network" header; the server rows follow it. */
    private float networkHeaderY() {
        return libraryRow(places.size() - 1).bottom + 60;
    }

    private void open(Entry entry) {
        switch (entry.kind) {
            case SERVER:
                // Like picking a place in the sidebar: start a fresh path at that server.
                while (stack.size() > 1) stack.remove(stack.size() - 1);
                currentServer = entry;
                push(new Level(entry.title, entry.loader));
                break;
            case FOLDER: push(new Level(entry.title, entry.loader)); break;
            case VIDEO:
                // Previous / next walk the videos of this folder in the current sort order.
                final List<Entry> videos = new ArrayList<>();
                for (Entry item : top().shown) if (item.kind == Entry.Kind.VIDEO) videos.add(item);
                playlist = videos;
                startPlayback(entry);
                break;
        }
    }

    /** Plays the video `offset` places from the current one in the playlist, if there is one. */
    private void playAdjacent(int offset) {
        final int index = playlist.indexOf(playingEntry) + offset;
        if (playlist.contains(playingEntry) && index >= 0 && index < playlist.size()) startPlayback(playlist.get(index));
    }

    /** What to play when the current video ends (see endAction), or null to stop. */
    private Entry nextAfterEnd() {
        final int index = playlist.indexOf(playingEntry);
        switch (endAction) {
            case END_NEXT: return hasAdjacent(1) ? playlist.get(index + 1) : null;
            case END_REPEAT_ONE: return playingEntry;
            case END_REPEAT_ALL: return index >= 0 ? playlist.get((index + 1) % playlist.size()) : playingEntry;
            default: return null;
        }
    }

    private boolean hasAdjacent(int offset) {
        final int index = playlist.indexOf(playingEntry);
        return index >= 0 && index + offset >= 0 && index + offset < playlist.size();
    }

    private void goBack() {
        if (stack.size() > 1) popTo(stack.size() - 2);
        else if (library) closeLibrary();
    }

    /** The browser is showing: on its own, or as the library over a playing video. */
    private boolean inBrowser() {
        return !playing || library;
    }

    private void openLibrary() {
        library = true;
        popup = null;
        hover = currentTarget();
        invalidate();
    }

    private void closeLibrary() {
        library = false;
        showOverlay();
        hover = currentTarget();
    }

    /** Returns to the folder at {@code level} in the path (0 is the server list). */
    private void popTo(int level) {
        keyboardOpen = false;
        while (stack.size() > level + 1) stack.remove(stack.size() - 1);
        if (stack.size() == 1) currentServer = null;
        top().scroll = top().scrollTarget;  // finish any scroll animation that was interrupted
        hover = currentTarget();
        invalidate();
    }

    // ------------------------------------------------------------------------------------------
    // SMB server form

    private void openServerForm(Smb.Server server) {
        form = new ServerForm(server != null ? server.copy() : new Smb.Server());
        formField = -1;
        keyboardOpen = false;
        popup = null;
        hover = currentTarget();
        invalidate();
    }

    private void closeServerForm() {
        form = null;
        formField = -1;
        keyboardOpen = false;
        hover = currentTarget();
        invalidate();
    }

    /**
     * Connects with the form's settings, then saves them and opens the server. A failed connection
     * is shown in the form; pressing Save again then saves anyway.
     */
    private void saveServerForm() {
        final ServerForm current = form;
        final Smb.Server server = current.toServer();
        if (server.host.isEmpty()) {
            current.error = "Enter the server's host name or IP address";
            invalidate();
            return;
        }
        final boolean force = current.error != null;
        current.busy = true;
        current.error = null;
        invalidate();
        io.execute(() -> {
            String error = null;
            Entry entry = null;
            try {
                entry = Smb.entry(server);
                if (!force) entry.loader.load();
            } catch (Exception e) {
                Log.w(TAG, "Connecting to " + server.host, e);
                error = describe(e);
            }
            if (error == null) {
                try {
                    Smb.save(configFile, current.original, server);
                } catch (Exception e) {
                    Log.e(TAG, "Saving " + configFile, e);
                    error = "Could not save: " + describe(e);
                    entry = null;
                }
            }
            final String failure = error;
            final Entry opened = entry;
            handler.post(() -> {
                if (form != current) return;
                current.busy = false;
                if (failure != null) {
                    current.error = failure;
                    invalidate();
                    return;
                }
                closeServerForm();
                reloadRoot();
                open(opened);
            });
        });
    }

    private void removeServer() {
        final Smb.Server server = form.original;
        closeServerForm();
        io.execute(() -> {
            try {
                Smb.save(configFile, server, null);
            } catch (Exception e) {
                Log.e(TAG, "Saving " + configFile, e);
            }
            handler.post(this::reloadRoot);
        });
    }

    /** The text the keyboard edits: a form field, or the folder's search query. */
    private String keyboardText() {
        return form != null && formField >= 0 ? form.values[formField] : top().query;
    }

    private void setKeyboardText(String text) {
        if (form != null && formField >= 0) {
            form.values[formField] = text;
            form.error = null;
            return;
        }
        final Level level = top();
        level.query = text;
        refilter(level);
        scrollTo(level, 0, true);
    }

    // ------------------------------------------------------------------------------------------
    // Playback

    private void startPlayback(Entry entry) {
        savePosition();  // of the video being switched away from
        final int id = ++session;
        resumeAt = positions.get(entry.thumbnailKey);
        resumeOfferUntil = 0;
        noticeUntil = 0;
        history.add(entry);
        final int nameHint = VideoMode.guess(entry.title);
        final int savedMode = viewModes.get(entry.thumbnailKey);
        audioDelayMs = entry.thumbnailKey != null ? audioDelays.getInt(entry.thumbnailKey, 0) : 0;
        final double speed = SPEEDS[speedIndex], delay = audioDelayMs / 1000.0;
        playingEntry = entry;
        playing = true;
        library = false;
        recenterAt = 0;
        playingTitle = entry.title;
        opening = true;
        playError = null;
        lastSecond = -1;
        hover = TARGET_NONE;
        showOverlay();
        io.execute(() -> {
            try {
                final Entry.Playable playable = entry.opener.open();
                handler.post(() -> {
                    if (!playing || id != session) {
                        if (playable.smb != null) playable.smb.close();
                        return;
                    }
                    opening = false;
                    final String[] subtitleNames = new String[playable.subtitles.size()];
                    final byte[][] subtitleData = new byte[subtitleNames.length][];
                    for (int i = 0; i < subtitleNames.length; i++) {
                        subtitleNames[i] = playable.subtitles.get(i).name;
                        subtitleData[i] = playable.subtitles.get(i).data;
                    }
                    vr(() -> {
                        activity.nativePlay(playable.url, playable.smb, nameHint, savedMode, subtitleNames, subtitleData);
                        activity.nativeSetSpeed(speed);
                        activity.nativeSetAudioDelay(delay);
                        activity.vrSession = id;
                    });
                    invalidate();
                });
            } catch (Exception e) {
                Log.e(TAG, "Opening " + entry.title, e);
                final String message = describe(e);
                handler.post(() -> {
                    if (id != session) return;
                    opening = false;
                    playError = message;
                    invalidate();
                });
            }
        });
    }

    private void stopPlayback() {
        savePosition();
        resumeAt = -1;
        popup = null;
        slider = SLIDER_NONE;
        library = false;
        recenterAt = 0;
        session++;
        playing = false;
        overlay = false;
        hover = TARGET_NONE;
        vr(() -> {
            activity.nativeStop();
            activity.vrSession = -1;
            activity.nativeSetPanelVisible(true, true);
        });
        invalidate();
    }

    /** Remembers where the playing video is, so it can be resumed later. */
    private void savePosition() {
        final MainActivity.PlayerStatus status = status();
        if (!playing || playingEntry == null || status == null || status.state != MainActivity.STATE_PLAYING) return;
        if (resumeAt > 0) return;  // offer still open: keep the saved point, not the restart position
        positions.save(playingEntry.thumbnailKey, status.position, status.duration);
        lastPositionSave = SystemClock.uptimeMillis();
    }

    private boolean resumeOffered() {
        return resumeAt > 0 && resumeOfferUntil > SystemClock.uptimeMillis();
    }

    private void endResumeOffer() {
        resumeAt = -1;
        hover = currentTarget();
        invalidate();
    }

    /** Player status for the current session, or null while it has not started yet. */
    private MainActivity.PlayerStatus status() {
        final MainActivity.PlayerStatus status = activity.status;
        return status.session == session ? status : null;
    }

    private void showOverlay() {
        overlay = true;
        overlayActivity = SystemClock.uptimeMillis();
        vr(() -> activity.nativeSetPanelVisible(true, true));
        invalidate();
    }

    private void hideOverlay() {
        overlay = false;
        overlayFadeUntil = SystemClock.uptimeMillis() + PANEL_FADE_MS;  // keep drawing the bar while it fades
        popup = null;
        slider = SLIDER_NONE;
        vr(() -> activity.nativeSetPanelVisible(false, true));
    }

    private void seekBy(double seconds) {
        vr(() -> activity.nativeSeek(activity.nativePosition() + seconds));
    }

    private static final String[] PROJECTION_LABELS = {"Flat screen", "180°", "360°", "Fisheye"};
    private static final String[] PROJECTION_ICONS = {"view-fullscreen", "globe", "globe", "globe"};
    private static final String[] STEREO_LABELS = {"2D", "3D side-by-side", "3D top-bottom"};
    private static final String[] STEREO_ICONS = {"view-fullscreen", "view-split-left-right", "view-split-top-bottom"};

    private void pressButton(int index) {
        final MainActivity.PlayerStatus status = status();
        switch (index) {
            case BUTTON_BACK: seekBy(-30); break;
            case BUTTON_PLAY:
                final boolean paused = status != null && status.paused;
                vr(() -> activity.nativeSetPaused(!paused));
                break;
            case BUTTON_FORWARD: seekBy(30); break;
            case BUTTON_PREVIOUS: playAdjacent(-1); break;
            case BUTTON_NEXT: playAdjacent(1); break;
            case BUTTON_VOLUME:
                slider = SLIDER_VOLUME;
                hover = currentTarget();
                break;
            case BUTTON_TRACKS: openTracks(); break;
            case BUTTON_LIBRARY: openLibrary(); break;
            case BUTTON_SETTINGS: openSettings(); break;
            case BUTTON_RECENTER: startRecenter(); break;
            case BUTTON_STOP: stopPlayback(); break;
            default: break;
        }
    }

    // Volume: the system media volume, so it also matches the headset's volume keys.

    private float volumeFraction() {
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
    }

    private void setVolumeFraction(float fraction) {
        final int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(Math.max(0, Math.min(1, fraction)) * max), 0);
        volumeBeforeMute = -1;
        invalidate();
    }

    private void toggleMute() {
        final int volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (volume > 0) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            volumeBeforeMute = volume;
        } else {
            final int restore = volumeBeforeMute > 0 ? volumeBeforeMute : audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2;
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, restore, 0);
            volumeBeforeMute = -1;
        }
        invalidate();
    }

    // Slider popups ------------------------------------------------------------------------------

    private static RectF sliderPopup(int which) {
        final float cx = BUTTONS[which == SLIDER_VOLUME ? BUTTON_VOLUME : BUTTON_SETTINGS].centerX();
        return new RectF(cx - 55, BUTTON_TOP - 480, cx + 55, BUTTON_TOP - 14);
    }

    /** The track; the tilt slider leaves room above it for its value. */
    private static RectF sliderTrack(int which) {
        final RectF popup = sliderPopup(which);
        return new RectF(popup.centerX() - 11, popup.top + (which == SLIDER_TILT ? 84 : 36), popup.centerX() + 11,
                popup.bottom - 130);
    }

    /** Mute (volume) or level (tilt), under the track. */
    private static RectF sliderButton(int which) {
        final RectF popup = sliderPopup(which);
        return new RectF(popup.left + 10, popup.bottom - 100, popup.right - 10, popup.bottom - 10);
    }

    private static final int TILT_MAX = 40;  // degrees either way

    private float sliderFraction() {
        return slider == SLIDER_VOLUME ? volumeFraction() : (tilt + TILT_MAX) / (2f * TILT_MAX);
    }

    private void dragSlider() {
        final RectF track = sliderTrack(slider);
        final float fraction = Math.max(0, Math.min(1, (track.bottom - pointerY) / track.height()));
        if (slider == SLIDER_VOLUME) {
            setVolumeFraction(fraction);
        } else {
            applyTilt(Math.round(fraction * 2 * TILT_MAX) - TILT_MAX);
            invalidate();
        }
    }

    private void pressSliderButton() {
        if (slider == SLIDER_VOLUME) {
            toggleMute();
        } else {
            applyTilt(0);
            saveTilt();
            invalidate();
        }
    }

    /** Tracks popup: audio track and subtitles, each opening its own list. */
    private void openTracks() {
        final RectF anchor = BUTTONS[BUTTON_TRACKS];
        final int id = session;
        vr(() -> {
            final String[] audioTracks = activity.nativeAudioTracks();
            final String[] subtitleTracks = activity.nativeSubtitleTracks();
            final int audioTrack = activity.nativeAudioTrack();
            final int subtitleTrack = activity.nativeSubtitleTrack();
            handler.post(() -> {
                if (id != session || !playing) return;
                final String[] subtitleChoices = new String[subtitleTracks.length + 1];
                subtitleChoices[0] = "Off";
                System.arraycopy(subtitleTracks, 0, subtitleChoices, 1, subtitleTracks.length);
                final String audioLabel = audioTrack >= 0 && audioTrack < audioTracks.length ? audioTracks[audioTrack] : "None";
                openPopup(new Popup(anchor, true,
                        new String[] {"Audio: " + audioLabel, "Subtitles: " + subtitleChoices[subtitleTrack + 1]},
                        new String[] {"languages", "add-subtitle"}, -1, choice -> {
                            if (choice == 0) {
                                if (audioTracks.length == 0) return;
                                openPopup(new Popup(anchor, true, audioTracks, null, audioTrack,
                                        pick -> vr(() -> activity.nativeSelectAudioTrack(pick))));
                            } else {
                                openPopup(new Popup(anchor, true, subtitleChoices, null, subtitleTrack + 1,
                                        pick -> vr(() -> activity.nativeSelectSubtitleTrack(pick - 1))));
                            }
                        }));
            });
        });
    }

    // Flat screen shape, playback speed, and what happens when a video ends; see openSettings.
    private static final float[] SCREEN_WIDTHS = {2.5f, 4, 6, 9};
    private static final String[] SCREEN_SIZE_LABELS = {"Small (2.5 m)", "Medium (4 m)", "Large (6 m)", "Huge (9 m)"};
    private static final float[] SCREEN_DISTANCES = {2.5f, 4, 6, 10};
    private static final String[] SCREEN_DISTANCE_LABELS = {"Near (2.5 m)", "Medium (4 m)", "Far (6 m)", "Very far (10 m)"};
    private static final float[] SCREEN_CURVES = {0, 0.4f, 0.7f, 1};
    private static final String[] SCREEN_CURVE_LABELS = {"Flat", "Slight", "Medium", "Strong"};
    // Fisheye lens field of view: 180° lenses, and the wider ones of many VR cameras. Remembered for
    // all fisheye videos.
    private static final int[] FISHEYE_FOVS = {180, 190, 200, 210, 220};
    private static final double[] SPEEDS = {0.5, 0.75, 1, 1.25, 1.5, 2};
    private static final int SPEED_NORMAL = 2;
    private static final int END_STOP = 0, END_NEXT = 1, END_REPEAT_ONE = 2, END_REPEAT_ALL = 3;
    private static final String[] END_LABELS = {"Stop", "Play the next video", "Repeat this video", "Repeat the folder"};
    private static final int AUDIO_DELAY_STEP_MS = 50, AUDIO_DELAY_MAX_MS = 2000;

    /**
     * Settings popup: one row per setting, each opening its own list of choices. Screen shape
     * rows only show for flat video.
     */
    private void openSettings() {
        final int mode = currentMode();
        final RectF anchor = BUTTONS[BUTTON_SETTINGS];
        final List<String> labels = new ArrayList<>(), rowIcons = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        row(labels, rowIcons, actions, "Projection: " + PROJECTION_LABELS[VideoMode.projection(mode)],
                PROJECTION_ICONS[VideoMode.projection(mode)],
                () -> openPopup(new Popup(anchor, true, PROJECTION_LABELS, PROJECTION_ICONS, VideoMode.projection(mode),
                        pick -> setMode(VideoMode.make(pick, VideoMode.stereo(currentMode()))))));
        row(labels, rowIcons, actions, "Stereo: " + STEREO_LABELS[VideoMode.stereo(mode)], STEREO_ICONS[VideoMode.stereo(mode)],
                () -> openPopup(new Popup(anchor, true, STEREO_LABELS, STEREO_ICONS, VideoMode.stereo(mode),
                        pick -> setMode(VideoMode.make(VideoMode.projection(currentMode()), pick)))));
        row(labels, rowIcons, actions, "Tilt: " + tiltLabel(tilt), "transform-move-vertical", () -> {
            slider = SLIDER_TILT;
            hover = currentTarget();
            invalidate();
        });
        if (VideoMode.projection(mode) == VideoMode.FLAT) {
            row(labels, rowIcons, actions, "Screen size: " + SCREEN_SIZE_LABELS[screenSize], "transform-scale",
                    () -> openPopup(new Popup(anchor, true, SCREEN_SIZE_LABELS, null, screenSize, pick -> {
                        screenSize = pick;
                        saveScreen();
                    })));
            row(labels, rowIcons, actions, "Distance: " + SCREEN_DISTANCE_LABELS[screenDistance], "measure",
                    () -> openPopup(new Popup(anchor, true, SCREEN_DISTANCE_LABELS, null, screenDistance, pick -> {
                        screenDistance = pick;
                        saveScreen();
                    })));
            row(labels, rowIcons, actions, "Curve: " + SCREEN_CURVE_LABELS[screenCurve], "draw-bezier-curves",
                    () -> openPopup(new Popup(anchor, true, SCREEN_CURVE_LABELS, null, screenCurve, pick -> {
                        screenCurve = pick;
                        saveScreen();
                    })));
        }
        if (VideoMode.projection(mode) == VideoMode.FISHEYE) {
            final String[] fovs = new String[FISHEYE_FOVS.length];
            for (int i = 0; i < fovs.length; i++) fovs[i] = FISHEYE_FOVS[i] + "°";
            row(labels, rowIcons, actions, "Lens field of view: " + fovs[fisheyeFov], "globe",
                    () -> openPopup(new Popup(anchor, true, fovs, null, fisheyeFov, pick -> {
                        fisheyeFov = pick;
                        saveScreen();
                    })));
        }
        row(labels, rowIcons, actions, "Speed: " + speedLabel(SPEEDS[speedIndex]), "speedometer", () -> {
            final String[] speeds = new String[SPEEDS.length];
            for (int i = 0; i < SPEEDS.length; i++) speeds[i] = speedLabel(SPEEDS[i]);
            openPopup(new Popup(anchor, true, speeds, null, speedIndex, pick -> {
                speedIndex = pick;
                final double speed = SPEEDS[pick];
                vr(() -> activity.nativeSetSpeed(speed));
            }));
        });
        row(labels, rowIcons, actions, "Audio delay: " + delayLabel(audioDelayMs), "player-time", () -> openAudioDelay(anchor));
        row(labels, rowIcons, actions, "At the end: " + END_LABELS[endAction], "media-playlist-repeat",
                () -> openPopup(new Popup(anchor, true, END_LABELS, null, endAction, pick -> {
                    endAction = pick;
                    settings.edit().putInt("end_action", pick).apply();
                })));
        openPopup(new Popup(anchor, true, labels.toArray(new String[0]), rowIcons.toArray(new String[0]), -1,
                choice -> actions.get(choice).run()));
    }

    private static void row(List<String> labels, List<String> icons, List<Runnable> actions, String label, String icon,
                            Runnable action) {
        labels.add(label);
        icons.add(icon);
        actions.add(action);
    }

    /** Lip-sync: steps the sound earlier or later; stays open so several steps can be taken. */
    private void openAudioDelay(RectF anchor) {
        openPopup(new Popup(anchor, true, new String[] {
                "Sound earlier (−" + AUDIO_DELAY_STEP_MS + " ms)", "Sound later (+" + AUDIO_DELAY_STEP_MS + " ms)",
                "No delay (now " + delayLabel(audioDelayMs) + ")"}, null, -1, pick -> {
            final int delay = pick == 0 ? audioDelayMs - AUDIO_DELAY_STEP_MS : pick == 1 ? audioDelayMs + AUDIO_DELAY_STEP_MS : 0;
            setAudioDelay(Math.max(-AUDIO_DELAY_MAX_MS, Math.min(AUDIO_DELAY_MAX_MS, delay)));
            if (pick != 2) openAudioDelay(anchor);
        }));
    }

    /** Applies an audio delay and remembers it for the playing video. */
    private void setAudioDelay(int milliseconds) {
        audioDelayMs = milliseconds;
        vr(() -> activity.nativeSetAudioDelay(milliseconds / 1000.0));
        if (playingEntry == null || playingEntry.thumbnailKey == null) return;
        if (milliseconds == 0) audioDelays.edit().remove(playingEntry.thumbnailKey).apply();
        else audioDelays.edit().putInt(playingEntry.thumbnailKey, milliseconds).apply();
    }

    private static String delayLabel(int milliseconds) {
        return milliseconds == 0 ? "none" : (milliseconds > 0 ? "sound +" : "sound −") + Math.abs(milliseconds) + " ms";
    }

    private static String speedLabel(double speed) {
        final String number = speed == Math.rint(speed) ? String.valueOf((int) speed) : String.valueOf(speed);
        return number + "×" + (speed == 1 ? " (normal)" : "");
    }

    private void saveScreen() {
        settings.edit().putInt("screen_size", screenSize).putInt("screen_distance", screenDistance)
                .putInt("screen_curve", screenCurve).putInt("fisheye_fov", fisheyeFov).apply();
        applyScreen();
    }

    private void applyScreen() {
        final float width = SCREEN_WIDTHS[screenSize], distance = SCREEN_DISTANCES[screenDistance];
        final float curve = SCREEN_CURVES[screenCurve];
        final float fov = FISHEYE_FOVS[fisheyeFov];
        vr(() -> {
            activity.nativeSetScreen(width, distance, curve);
            activity.nativeSetFisheyeFov(fov);
        });
    }

    private static int clampIndex(int index, int count) {
        return Math.max(0, Math.min(count - 1, index));
    }

    // Tilt: raises or lowers the video from straight ahead (e.g. to watch lying back). Kept across
    // videos and sessions.

    private static String tiltLabel(int degrees) {
        return degrees == 0 ? "Level" : degrees > 0 ? "Up " + degrees + "°" : "Down " + -degrees + "°";
    }

    /** Moves the video now; saveTilt() keeps it (done once a drag ends, not for every step). */
    private void applyTilt(int degrees) {
        if (degrees == tilt) return;
        tilt = degrees;
        vr(() -> activity.nativeSetTilt(degrees));
    }

    private void saveTilt() {
        settings.edit().putInt("tilt", tilt).apply();
    }

    /** Recenters after a short countdown so the user can turn to where the video should be. */
    private void startRecenter() {
        final int id = session;
        recenterAt = SystemClock.uptimeMillis() + RECENTER_DELAY_MS;
        if (inBrowser()) invalidate();
        else showOverlay();
        handler.postDelayed(() -> {
            if (recenterAt == 0 || id != session) return;
            recenterAt = 0;
            vr(activity::nativeRecenter);
            overlayActivity = SystemClock.uptimeMillis();
            invalidate();
        }, RECENTER_DELAY_MS);
    }

    private int currentMode() {
        final MainActivity.PlayerStatus status = status();
        return status != null ? status.mode : 0;
    }

    /** Applies a layout the user picked and remembers it for this video. */
    private void setMode(int mode) {
        vr(() -> activity.nativeSetMode(mode));
        final MainActivity.PlayerStatus status = status();
        viewModes.set(playingEntry.thumbnailKey, mode, status != null ? status.autoMode : -1);
        tileTexts.remove(playingEntry);  // its badge may change
    }

    private String buttonIcon(int index, MainActivity.PlayerStatus status) {
        switch (index) {
            case BUTTON_BACK: return "media-seek-backward";
            case BUTTON_PLAY: return status != null && status.paused ? "media-playback-start" : "media-playback-pause";
            case BUTTON_FORWARD: return "media-seek-forward";
            case BUTTON_PREVIOUS: return "media-skip-backward";
            case BUTTON_NEXT: return "media-skip-forward";
            case BUTTON_VOLUME: {
                final float volume = volumeFraction();
                return volume <= 0 ? "audio-volume-muted" : volume < 0.34f ? "audio-volume-low"
                        : volume < 0.67f ? "audio-volume-medium" : "audio-volume-high";
            }
            case BUTTON_TRACKS: return "add-subtitle";
            case BUTTON_LIBRARY: return "view-list-icons";
            case BUTTON_SETTINGS: return "configure";
            case BUTTON_RECENTER: return "crosshairs";
            default: return "media-playback-stop";
        }
    }

    private static String buttonLabel(int index) {
        switch (index) {
            case BUTTON_BACK: case BUTTON_FORWARD: return "30s";
            default: return "";
        }
    }

    private boolean buttonEnabled(int index) {
        if (index == BUTTON_PREVIOUS) return hasAdjacent(-1);
        if (index == BUTTON_NEXT) return hasAdjacent(1);
        return true;
    }

    private static RectF[] buttonRects() {
        final RectF[] rects = new RectF[BUTTON_COUNT];
        final float top = BUTTON_TOP, bottom = BUTTON_BOTTOM, gap = 16;
        // Center: previous, -30s, play/pause, +30s, next.
        final float cx = BAR.centerX(), playW = 130, seekW = 150, skipW = 110;
        rects[BUTTON_PLAY] = new RectF(cx - playW / 2, top, cx + playW / 2, bottom);
        rects[BUTTON_BACK] = new RectF(rects[BUTTON_PLAY].left - gap - seekW, top, rects[BUTTON_PLAY].left - gap, bottom);
        rects[BUTTON_PREVIOUS] = new RectF(rects[BUTTON_BACK].left - gap - skipW, top, rects[BUTTON_BACK].left - gap, bottom);
        rects[BUTTON_FORWARD] = new RectF(rects[BUTTON_PLAY].right + gap, top, rects[BUTTON_PLAY].right + gap + seekW, bottom);
        rects[BUTTON_NEXT] = new RectF(rects[BUTTON_FORWARD].right + gap, top, rects[BUTTON_FORWARD].right + gap + skipW, bottom);
        // Left: volume (opens the slider popup), then audio / subtitle tracks.
        rects[BUTTON_VOLUME] = new RectF(BAR.left + 40, top, BAR.left + 130, bottom);
        rects[BUTTON_TRACKS] = new RectF(BAR.left + 146, top, BAR.left + 236, bottom);
        // Right: settings.
        rects[BUTTON_SETTINGS] = new RectF(BAR.right - 130, top, BAR.right - 40, bottom);
        // Above the bar, centered: library, recenter, stop (drawn as circles).
        final float r = ROUND_BUTTON_RADIUS, spacing = 2 * r + 36;
        final int[] round = {BUTTON_LIBRARY, BUTTON_RECENTER, BUTTON_STOP};
        for (int i = 0; i < round.length; i++) {
            final float x = cx + (i - 1) * spacing;
            rects[round[i]] = new RectF(x - r, ROUND_BUTTON_Y - r, x + r, ROUND_BUTTON_Y + r);
        }
        return rects;
    }

    // ------------------------------------------------------------------------------------------
    // Events (posted from the VR thread)

    void onTick() {
        if (recenterAt > 0) invalidate();  // countdown
        updateClockAndBattery();
        if (!playing) return;
        final MainActivity.PlayerStatus status = status();
        if (status == null) return;
        final int state = status.state;
        if (state == MainActivity.STATE_ENDED) {
            positions.save(playingEntry.thumbnailKey, 0, 0);  // finished: nothing to resume
            final Entry next = nextAfterEnd();
            if (next != null) startPlayback(next);
            else stopPlayback();
            return;
        }
        final long now = SystemClock.uptimeMillis();
        if (state == MainActivity.STATE_PLAYING) {
            if (resumeAt > 0 && resumeOfferUntil == 0) {
                // Offer once playback is under way; ignoring it keeps playing from the start.
                resumeOfferUntil = now + RESUME_OFFER_MS;
                showOverlay();
                final int id = session;
                handler.postDelayed(() -> {
                    if (id == session && resumeAt > 0) endResumeOffer();
                }, RESUME_OFFER_MS);
            }
            if (resumeAt <= 0 && now - lastPositionSave > POSITION_SAVE_MS) savePosition();
        }
        if (state == MainActivity.STATE_ERROR && playError == null) {
            final String error = status.error;
            playError = error != null && !error.isEmpty() ? error : "Could not play this video";
            showOverlay();
        }
        if (status.reconnecting && !lastReconnecting) showOverlay();  // says what is going on
        if (state != lastState || status.paused != lastPaused || status.mode != lastMode
                || status.reconnecting != lastReconnecting) {
            invalidate();
        }
        if (overlay) {
            final boolean idle = state == MainActivity.STATE_PLAYING && !status.paused && !status.reconnecting
                    && playError == null && SystemClock.uptimeMillis() >= noticeUntil;
            if (idle && popup == null && slider == SLIDER_NONE && !library && recenterAt == 0 && !resumeOffered() && SystemClock.uptimeMillis() - overlayActivity > OVERLAY_TIMEOUT_MS) hideOverlay();
            final int second = (int) status.position;
            if (second != lastSecond) {
                lastSecond = second;
                invalidate();
            }
        }
        lastState = state;
        lastPaused = status.paused;
        lastReconnecting = status.reconnecting;
        lastMode = status.mode;
    }

    /** Redraws the info pane when the minute or the battery level changes. */
    private void updateClockAndBattery() {
        final long now = System.currentTimeMillis();
        final int minute = (int) (now / 60000);
        boolean changed = minute != lastMinute;
        lastMinute = minute;
        if (now - batteryCheckedAt > 30000) {
            batteryCheckedAt = now;
            // The sticky broadcast holds the latest state; no receiver needs to stay registered.
            final Intent battery = activity.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                final int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                final int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                final int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                final int percent = level >= 0 && scale > 0 ? Math.round(100f * level / scale) : -1;
                final boolean nowCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                changed |= percent != batteryPercent || nowCharging != charging;
                batteryPercent = percent;
                charging = nowCharging;
            }
        }
        if (changed) invalidate();
    }

    /** A problem the player reports that does not stop playback: shown in the middle for a while. */
    void showNotice(int noticeSession, String text) {
        if (noticeSession != session || !playing) return;
        notice = text;
        noticeUntil = SystemClock.uptimeMillis() + NOTICE_MS;
        showOverlay();
        handler.postDelayed(this::invalidate, NOTICE_MS + 20);
    }

    void onPointer(float u, float v) {
        pointerX = u < 0 ? -1 : u * W;
        pointerY = v < 0 ? -1 : v * PANEL_H;
        if (draggingScrollbar && pointerY >= 0) {
            dragScrollbar(top());
            return;
        }
        if (draggingSlider && pointerX >= 0) {
            dragSlider();
            return;
        }
        final int target = currentTarget();
        if (target != hover) {
            hover = target;
            overlayActivity = SystemClock.uptimeMillis();
            invalidate();
        } else if (hover == HOVER_SEEK) {
            invalidate();  // seek position marker follows the pointer
        }
    }

    void onTap() {
        if (popup != null) {
            final Popup open = popup;
            popup = null;
            if (hover >= TARGET_POPUP && hover < TARGET_POPUP + open.labels.length) open.onPick.accept(hover - TARGET_POPUP);
            overlayActivity = SystemClock.uptimeMillis();
            hover = currentTarget();
            invalidate();
            return;
        }
        if (!inBrowser()) {
            tapOverlay();
            return;
        }
        if (keyboardOpen) {
            // Modal: keys type, anything else closes the keyboard.
            if (hover >= TARGET_KEY && hover < TARGET_KEY + KEY_LABELS.size()) pressKey(hover - TARGET_KEY);
            else closeKeyboard();
            hover = currentTarget();
            invalidate();
            return;
        }
        if (form != null) {
            // Modal too: fields open the keyboard; only Cancel or Back close it, so typing is not lost.
            if (form.busy) return;
            if (hover == TARGET_FORM_SMB || hover == TARGET_FORM_NFS) {
                form.nfs = hover == TARGET_FORM_NFS;
                form.error = null;
            } else if (hover >= TARGET_FORM_FIELD && hover < TARGET_FORM_FIELD + form.fieldCount()) {
                formField = hover - TARGET_FORM_FIELD;
                keyboardOpen = true;
            } else if (hover == TARGET_FORM_SAVE) {
                saveServerForm();
            } else if (hover == TARGET_FORM_REMOVE) {
                removeServer();
            } else if (hover == TARGET_FORM_CANCEL) {
                closeServerForm();
            }
            hover = currentTarget();
            invalidate();
            return;
        }
        final Level level = top();
        if (hover >= TARGET_SERVER_EDIT && hover < TARGET_SERVER_EDIT + root().items.size()) {
            openServerForm(root().items.get(hover - TARGET_SERVER_EDIT).serverSettings);
        } else if (hover == TARGET_RETURN) {
            closeLibrary();
        } else if (hover == TARGET_ADD_SERVER) {
            openServerForm(null);
        } else if (hover == TARGET_SIGN_IN) {
            openServerForm(currentServer.serverSettings);
        } else if (hover >= 0 && hover < level.shown.size()) {
            open(level.shown.get(hover));
        } else if (hover >= TARGET_SIDEBAR && hover < TARGET_SIDEBAR + root().items.size()) {
            open(root().items.get(hover - TARGET_SIDEBAR));
        } else if (hover == TARGET_BACK) {
            goBack();
        } else if (hover == TARGET_REFRESH) {
            load(level);
        } else if (hover == TARGET_RESCAN) {
            reloadRoot();
        } else if (hover >= TARGET_PLACE && hover < TARGET_PLACE + places.size()) {
            openPlace(places.get(hover - TARGET_PLACE));
        } else if (hover >= TARGET_CRUMB && hover < TARGET_CRUMB + stack.size()) {
            popTo(hover - TARGET_CRUMB);
        } else if (hover == TARGET_SORT) {
            final String[] labels = new String[Sort.values().length];
            for (Sort option : Sort.values()) labels[option.ordinal()] = option.label;
            openPopup(new Popup(SORT_BUTTON, false, labels, null, sort.ordinal(),
                    choice -> setSort(Sort.values()[choice], descending)));
        } else if (hover == TARGET_ORDER) {
            setSort(sort, !descending);
        } else if (hover == TARGET_RECENTER) {
            startRecenter();
        } else if (hover == TARGET_SEARCH) {
            formField = -1;
            keyboardOpen = true;
            hover = currentTarget();
            invalidate();
        }
    }

    private void closeKeyboard() {
        keyboardOpen = false;
        formField = -1;
    }

    private void tapOverlay() {
        if (!overlay) {
            showOverlay();
            return;
        }
        overlayActivity = SystemClock.uptimeMillis();
        if (slider != SLIDER_NONE) {
            // Modal: the slider and its button work, anything else closes the popup.
            if (hover == HOVER_SLIDER) {
                dragSlider();
                if (slider == SLIDER_TILT) saveTilt();
            } else if (hover == HOVER_SLIDER_BUTTON) {
                pressSliderButton();
            } else {
                slider = SLIDER_NONE;
            }
            hover = currentTarget();
            invalidate();
            return;
        }
        final MainActivity.PlayerStatus status = status();
        if (hover == HOVER_RESUME) {
            final double target = resumeAt;
            vr(() -> activity.nativeSeek(target));
            endResumeOffer();
        } else if (hover == HOVER_RESTART) {
            endResumeOffer();
        } else if (hover == HOVER_SEEK) {
            if (status != null && status.duration > 0) {
                final double target = status.duration * (pointerX - SEEK.left) / SEEK.width();
                vr(() -> activity.nativeSeek(target));
            }
        } else if (hover >= 0) {
            if (buttonEnabled(hover)) pressButton(hover);
        } else if (playError == null && !opening) {
            hideOverlay();
        }
        invalidate();
    }

    void onSwipe(int direction) {
        if (!inBrowser()) {
            // Seek with a brief on-screen indicator instead of the whole control bar. Repeated
            // swipes add up in the indicator.
            final long now = SystemClock.uptimeMillis();
            if (now > seekOsdUntil) seekOsdTotal = 0;
            seekOsdTotal += direction * SWIPE_SEEK_SECONDS;
            seekOsdUntil = now + SEEK_OSD_MS;
            seekBy(direction * SWIPE_SEEK_SECONDS);
            if (!overlay) vr(() -> activity.nativeSetPanelVisible(true, false));
            invalidate();
            handler.postDelayed(this::endSeekOsd, SEEK_OSD_MS + 20);
            return;
        }
        // In the browser the grid follows the finger instead (onTouchMove).
    }

    private void endSeekOsd() {
        if (SystemClock.uptimeMillis() < seekOsdUntil) return;  // a later swipe extended it
        // Hiding fades the panel out; leave its image (with the indicator) as it is meanwhile.
        if (playing && !overlay) vr(() -> activity.nativeSetPanelVisible(false, true));
        else invalidate();
    }

    void onPress() {
        if (!inBrowser()) {
            if (overlay && hover == HOVER_SLIDER) {
                draggingSlider = true;
                overlayActivity = SystemClock.uptimeMillis();
                dragSlider();
            }
            return;
        }
        if (hover != TARGET_SCROLLBAR) return;
        final Level level = top();
        final RectF thumb = scrollThumb(level);
        draggingScrollbar = true;
        updateThumbnailPause();
        // Grab the thumb where it was hit, or jump so its center lands under the pointer.
        scrollGrab = thumb.contains(SCROLL_TRACK.centerX(), pointerY) ? pointerY - thumb.top : thumb.height() / 2;
        dragScrollbar(level);
    }

    void onRelease() {
        if (draggingSlider && slider == SLIDER_TILT) saveTilt();
        draggingScrollbar = false;
        draggingSlider = false;
        updateThumbnailPause();
    }

    void onTouchMove(float delta) {
        if (!inBrowser() || draggingScrollbar) return;
        if (!touchScrolling) {
            touchTravel += delta;
            if (Math.abs(touchTravel) < SCROLL_SLOP) return;
            touchScrolling = true;
            delta = touchTravel;
            updateThumbnailPause();
        }
        final float pixels = delta * SCROLL_PIXELS_PER_PAD;
        flingSamples.addLast(new float[] {SystemClock.uptimeMillis(), pixels});
        final Level level = top();
        scrollTo(level, level.scrollTarget + pixels, false);
    }

    void onTouchEnd() {
        if (touchScrolling && inBrowser()) {
            // Keep gliding with the speed of the last ~100 ms of movement.
            final long now = SystemClock.uptimeMillis();
            float pixels = 0;
            for (float[] sample : flingSamples) if (now - sample[0] <= 100) pixels += sample[1];
            final Level level = top();
            scrollTo(level, level.scrollTarget + pixels / 0.1f * FLING_SECONDS, false);
        }
        touchTravel = 0;
        touchScrolling = false;
        flingSamples.clear();
        updateThumbnailPause();
    }

    void onBack() {
        if (popup != null || slider != SLIDER_NONE || (keyboardOpen && inBrowser())) {
            popup = null;
            slider = SLIDER_NONE;
            closeKeyboard();
            hover = currentTarget();
            invalidate();
        } else if (form != null && inBrowser()) {
            if (!form.busy) closeServerForm();
        } else if (library) {
            goBack();  // up a folder, or back to the video from the top level
        } else if (playing) {
            stopPlayback();
        } else if (stack.size() > 1) {
            goBack();
        } else {
            vr(activity::nativeShowQuitMenu);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Hit testing

    private static int rowCount(Level level) {
        return (level.shown.size() + COLUMNS - 1) / COLUMNS;
    }

    private static float maxScroll(Level level) {
        return Math.max(0, rowCount(level) * ROW_PITCH - GAP - VIEWPORT_H);
    }

    private static RectF tileRect(Level level, int index) {
        final int column = index % COLUMNS;
        final int row = index / COLUMNS;
        final float left = CONTENT_L + column * (TILE_W + GAP);
        final float top = CONTENT_T + row * ROW_PITCH - level.scroll;
        return new RectF(left, top, left + TILE_W, top + TILE_H);
    }

    private static RectF scrollThumb(Level level) {
        final float max = maxScroll(level);
        final float height = Math.max(SCROLL_THUMB_MIN, SCROLL_TRACK.height() * VIEWPORT_H / (VIEWPORT_H + max));
        final float top = SCROLL_TRACK.top + (SCROLL_TRACK.height() - height) * (max > 0 ? level.scroll / max : 0);
        return new RectF(SCROLL_TRACK.left, top, SCROLL_TRACK.right, top + height);
    }

    private void dragScrollbar(Level level) {
        final float thumbHeight = scrollThumb(level).height();
        final float travel = SCROLL_TRACK.height() - thumbHeight;
        final float fraction = travel > 0 ? (pointerY - scrollGrab - SCROLL_TRACK.top) / travel : 0;
        scrollTo(level, fraction * maxScroll(level), true);
    }

    /** Moves the grid toward {@code target} (clamped); {@code immediate} skips the easing. */
    private void scrollTo(Level level, float target, boolean immediate) {
        level.scrollTarget = Math.max(0, Math.min(maxScroll(level), target));
        if (immediate) level.scroll = level.scrollTarget;
        hover = currentTarget();
        invalidate();
        if (!animating && level.scroll != level.scrollTarget) {
            animating = true;
            updateThumbnailPause();
            handler.postDelayed(this::animateScroll, FRAME_MS);
        }
    }

    /** Thumbnail decoding competes for the CPU; hold it while the grid is moving. */
    private void updateThumbnailPause() {
        thumbnails.setPaused(animating || touchScrolling || draggingScrollbar);
    }

    private void animateScroll() {
        final Level level = top();
        final float remaining = level.scrollTarget - level.scroll;
        level.scroll = Math.abs(remaining) < 0.5f ? level.scrollTarget : level.scroll + remaining * SCROLL_EASE;
        hover = currentTarget();
        invalidate();
        if (level.scroll != level.scrollTarget) {
            handler.postDelayed(this::animateScroll, FRAME_MS);
        } else {
            animating = false;
            updateThumbnailPause();
        }
    }

    /** Edit (saved) or sign-in (found on the network) button at the end of an SMB server's sidebar row. */
    private static RectF serverEditButton(RectF row) {
        return new RectF(row.right - 76, row.top + 6, row.right - 6, row.bottom - 6);
    }

    /** A folder of an SMB server failed to open: offer to change the server's settings. */
    private boolean signInOffered(Level level) {
        return !level.loading && level.error != null && stack.size() > 1 && currentServer != null
                && currentServer.serverSettings != null;
    }

    private RectF sidebarRow(int index) {
        final float top = networkHeaderY() + 20 + index * SIDEBAR_ROW_H;
        return new RectF(16, top, SIDEBAR_W - 16, top + SIDEBAR_ROW_H - 6);
    }

    private void openPopup(Popup newPopup) {
        popup = newPopup;
        hover = currentTarget();
        invalidate();
    }

    private int currentTarget() {
        if (popup != null) return popupTarget();
        if (keyboardOpen && inBrowser()) return keyboardTarget();
        if (form != null && inBrowser()) return formTarget();
        return inBrowser() ? browserTarget() : overlayTarget();
    }

    private int keyboardTarget() {
        if (pointerX < 0) return TARGET_NONE;
        for (int i = 0; i < KEY_RECTS.size(); i++) if (KEY_RECTS.get(i).contains(pointerX, pointerY)) return TARGET_KEY + i;
        return TARGET_NONE;
    }

    private int formTarget() {
        if (pointerX < 0 || form.busy) return TARGET_NONE;
        for (int i = 0; i < form.fieldCount(); i++) {
            if (ServerForm.field(i).contains(pointerX, pointerY)) return TARGET_FORM_FIELD + i;
        }
        if (!form.original.saved && FORM_TYPE_SMB.contains(pointerX, pointerY)) return TARGET_FORM_SMB;
        if (!form.original.saved && FORM_TYPE_NFS.contains(pointerX, pointerY)) return TARGET_FORM_NFS;
        if (FORM_SAVE.contains(pointerX, pointerY)) return TARGET_FORM_SAVE;
        if (FORM_CANCEL.contains(pointerX, pointerY)) return TARGET_FORM_CANCEL;
        if (form.original.saved && FORM_REMOVE.contains(pointerX, pointerY)) return TARGET_FORM_REMOVE;
        return TARGET_NONE;
    }

    /** What a key shows and types, given Shift and the symbols layout. */
    private String keyLabel(int index) {
        if (index >= CHARACTER_KEYS) {
            final String label = KEY_LABELS.get(index);
            return label.equals(KEY_SYMBOLS) && keyboardSymbols ? KEY_LETTERS : label;
        }
        if (keyboardSymbols) {
            int offset = index;
            for (String row : SYMBOL_ROWS) {
                if (offset < row.length()) return String.valueOf(row.charAt(offset));
                offset -= row.length();
            }
        }
        final String letter = KEY_LABELS.get(index);
        return keyboardShift ? letter.toUpperCase(Locale.ROOT) : letter;
    }

    private void pressKey(int index) {
        final String key = KEY_LABELS.get(index);
        final String text = keyboardText();
        final int maxLength = form != null && formField >= 0 ? 128 : 40;
        if (index < CHARACTER_KEYS || key.equals(".")) {
            if (text.length() < maxLength) setKeyboardText(text + keyLabel(index));
        } else if (key.equals(KEY_DONE)) {
            closeKeyboard();
        } else if (key.equals(KEY_CLEAR)) {
            setKeyboardText("");
        } else if (key.equals(KEY_DELETE)) {
            if (!text.isEmpty()) setKeyboardText(text.substring(0, text.length() - 1));
        } else if (key.equals(KEY_SPACE)) {
            if (text.length() < maxLength) setKeyboardText(text + " ");
        } else if (key.equals(KEY_SHIFT)) {
            keyboardShift = !keyboardShift;
        } else if (key.equals(KEY_SYMBOLS)) {
            keyboardSymbols = !keyboardSymbols;
        }
        hover = currentTarget();
        invalidate();
    }

    private int popupTarget() {
        if (pointerX < 0) return TARGET_NONE;
        for (int i = 0; i < popup.labels.length; i++) {
            if (popup.row(i).contains(pointerX, pointerY)) return TARGET_POPUP + i;
        }
        return TARGET_NONE;
    }

    /**
     * Address bar segments: Network, server, folders… Leading segments collapse into "…" (which
     * opens the deepest hidden one) when the path is too long.
     */
    private List<Crumb> crumbs() {
        final float start = ADDRESS.left + 84, end = ADDRESS.right - 16;
        int first = 0;
        while (first < stack.size() - 1 && crumbsWidth(first) > end - start) first++;
        final List<Crumb> crumbs = new ArrayList<>();
        float x = start;
        if (first > 0) {
            final float width = addressPaint.measureText("…") + 2 * CRUMB_PAD;
            crumbs.add(new Crumb(first - 1, "…", new RectF(x, ADDRESS.top + 8, x + width, ADDRESS.bottom - 8)));
            x += width + CRUMB_SEPARATOR;
        }
        for (int i = first; i < stack.size(); i++) {
            final float width = Math.min(addressPaint.measureText(stack.get(i).title) + 2 * CRUMB_PAD, end - x);
            crumbs.add(new Crumb(i, stack.get(i).title, new RectF(x, ADDRESS.top + 8, x + width, ADDRESS.bottom - 8)));
            x += width + CRUMB_SEPARATOR;
        }
        return crumbs;
    }

    private float crumbsWidth(int first) {
        float width = first > 0 ? addressPaint.measureText("…") + 2 * CRUMB_PAD + CRUMB_SEPARATOR : 0;
        for (int i = first; i < stack.size(); i++) width += addressPaint.measureText(stack.get(i).title) + 2 * CRUMB_PAD;
        return width + CRUMB_SEPARATOR * (stack.size() - first - 1);
    }

    private int browserTarget() {
        if (pointerX < 0) return TARGET_NONE;
        if (pointerY > H) return library && RETURN_PANE.contains(pointerX, pointerY) ? TARGET_RETURN : TARGET_NONE;
        if (ADDRESS.contains(pointerX, pointerY)) {
            for (Crumb crumb : crumbs()) {
                if (crumb.rect.contains(pointerX, pointerY) && crumb.level < stack.size() - 1) return TARGET_CRUMB + crumb.level;
            }
            return TARGET_NONE;
        }
        if (BACK_BUTTON.contains(pointerX, pointerY)) return stack.size() > 1 || library ? TARGET_BACK : TARGET_NONE;
        if (REFRESH_BUTTON.contains(pointerX, pointerY)) return TARGET_REFRESH;
        if (SORT_BUTTON.contains(pointerX, pointerY)) return TARGET_SORT;
        if (SEARCH_FIELD.contains(pointerX, pointerY)) return TARGET_SEARCH;
        if (ORDER_BUTTON.contains(pointerX, pointerY)) return TARGET_ORDER;
        if (RECENTER_BUTTON.contains(pointerX, pointerY)) return TARGET_RECENTER;
        if (RESCAN_ROW.contains(pointerX, pointerY)) return TARGET_RESCAN;
        if (ADD_SERVER_ROW.contains(pointerX, pointerY)) return TARGET_ADD_SERVER;
        for (int i = 0; i < places.size(); i++) if (libraryRow(i).contains(pointerX, pointerY)) return TARGET_PLACE + i;
        final List<Entry> servers = root().items;
        for (int i = 0; i < servers.size(); i++) {
            final RectF row = sidebarRow(i);
            if (row.bottom > ADD_SERVER_ROW.top) break;
            if (servers.get(i).serverSettings != null && serverEditButton(row).contains(pointerX, pointerY)) return TARGET_SERVER_EDIT + i;
            if (row.contains(pointerX, pointerY)) return TARGET_SIDEBAR + i;
        }
        final Level level = top();
        if (signInOffered(level) && SIGN_IN_BUTTON.contains(pointerX, pointerY)) return TARGET_SIGN_IN;
        if (maxScroll(level) > 0 && pointerY >= SCROLL_TRACK.top && pointerY <= SCROLL_TRACK.bottom
                && pointerX >= SCROLL_TRACK.left - 16 && pointerX <= W) {
            return TARGET_SCROLLBAR;
        }
        if (pointerX < CONTENT_L || pointerX > CONTENT_R || pointerY < CONTENT_T || pointerY > CONTENT_B) return TARGET_NONE;
        final int column = (int) ((pointerX - CONTENT_L) / (TILE_W + GAP));
        final int row = (int) ((pointerY - CONTENT_T + level.scroll) / ROW_PITCH);
        final int index = row * COLUMNS + column;
        if (column >= COLUMNS || index >= level.shown.size()) return TARGET_NONE;
        return tileRect(level, index).contains(pointerX, pointerY) ? index : TARGET_NONE;
    }

    private int overlayTarget() {
        if (!overlay || pointerX < 0) return TARGET_NONE;
        if (resumeOffered() && slider == SLIDER_NONE) {
            if (RESUME_BUTTON.contains(pointerX, pointerY)) return HOVER_RESUME;
            if (RESTART_BUTTON.contains(pointerX, pointerY)) return HOVER_RESTART;
        }
        if (slider != SLIDER_NONE) {
            if (sliderButton(slider).contains(pointerX, pointerY)) return HOVER_SLIDER_BUTTON;
            if (sliderPopup(slider).contains(pointerX, pointerY)) return HOVER_SLIDER;
            return TARGET_NONE;
        }
        if (pointerX >= SEEK.left && pointerX <= SEEK.right && pointerY >= SEEK.top - 20 && pointerY <= SEEK.bottom + 20) {
            return HOVER_SEEK;
        }
        for (int i = 0; i < BUTTON_COUNT; i++) {
            if (BUTTONS[i].contains(pointerX, pointerY)) return i;
        }
        return TARGET_NONE;
    }

    // ------------------------------------------------------------------------------------------
    // Drawing

    private void draw() {
        drawPosted = false;
        if (surface == null) return;
        Canvas canvas;
        try {
            canvas = surface.lockHardwareCanvas();
        } catch (Exception e) {
            Log.w(TAG, "Hardware canvas unavailable, using software", e);
            try {
                canvas = surface.lockCanvas(null);
            } catch (Exception e2) {
                Log.e(TAG, "lockCanvas failed", e2);
                return;
            }
        }
        updateLiftSlots();
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        final List<Layer> panes = new ArrayList<>();
        final Layer base;
        if (inBrowser()) {
            base = this::drawBrowser;
            if (form != null) panes.add(this::drawServerForm);
            if (keyboardOpen) panes.add(this::drawKeyboard);
            if (recenterAt > 0) panes.add(c -> drawMessage(c, recenterMessage()));
        } else {
            base = this::drawOverlay;
            addOverlayPanes(panes);
        }
        if (popup != null) panes.add(this::drawPopup);
        final Layer tooltip = tooltip();
        if (tooltip != null) panes.add(tooltip);
        drawFrosted(canvas, base, panes);
        drawLiftStrip(canvas);
        surface.unlockCanvasAndPost(canvas);
        sendLifts();
    }

    // ------------------------------------------------------------------------------------------
    // Frosted panes

    /** One drawing step: the window, or a pane floating over what was drawn before it. */
    private interface Layer {
        void draw(Canvas canvas);
    }

    // Floating panes (popups, the keyboard, forms, messages) frost what is under them on the panel
    // itself, as native code does with the scene behind the panel: everything drawn before a pane
    // is also drawn into a small bitmap, which is blurred and fills the pane's glass. Scale and
    // blur roughly match the native glass blur as seen on the panel.
    private static final int FROST_SCALE = 16, FROST_W = W / FROST_SCALE, FROST_H = PANEL_H / FROST_SCALE;
    private static final int FROST_RADIUS = 2, FROST_PASSES = 3;  // box blurs, close to a Gaussian
    private final Bitmap frostSource = Bitmap.createBitmap(FROST_W, FROST_H, Bitmap.Config.ARGB_8888);
    private final Canvas frostCanvas = new Canvas(frostSource);
    // One blurred bitmap per pane in a frame: the hardware canvas reads them only when posted.
    private final List<Bitmap> frostBitmaps = new ArrayList<>();
    private final List<BitmapShader> frostShaders = new ArrayList<>();
    private final ByteBuffer frostPixels = ByteBuffer.allocateDirect(FROST_W * FROST_H * 4);
    private final int[] frostChannel = new int[FROST_W * FROST_H], frostScratch = new int[FROST_W * FROST_H];
    private final byte[] frostBytes = new byte[FROST_W * FROST_H * 4];
    private final Paint frostPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private BitmapShader frost;  // backdrop for MENU glass drawn now; null draws plain glass

    {
        frostPaint.setXfermode(new android.graphics.PorterDuffXfermode(PorterDuff.Mode.SRC));
    }

    private void drawFrosted(Canvas canvas, Layer base, List<Layer> panes) {
        base.draw(canvas);
        if (panes.isEmpty()) return;
        frostSource.eraseColor(Color.TRANSPARENT);
        frostCanvas.save();
        frostCanvas.scale(1f / FROST_SCALE, 1f / FROST_SCALE);
        base.draw(frostCanvas);
        for (int i = 0; i < panes.size(); i++) {
            frost = blurredFrost(i);
            panes.get(i).draw(canvas);
            if (i < panes.size() - 1) panes.get(i).draw(frostCanvas);  // under the next pane
        }
        frost = null;
        frostCanvas.restore();
    }

    /** A blurred copy of frostSource in pool slot {@code slot}, as a shader in panel coordinates. */
    private BitmapShader blurredFrost(int slot) {
        while (frostBitmaps.size() <= slot) {
            final Bitmap bitmap = Bitmap.createBitmap(FROST_W, FROST_H, Bitmap.Config.ARGB_8888);
            final BitmapShader shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            final Matrix matrix = new Matrix();
            matrix.setScale(FROST_SCALE, FROST_SCALE);
            shader.setLocalMatrix(matrix);
            frostBitmaps.add(bitmap);
            frostShaders.add(shader);
        }
        // Raw (premultiplied) pixels, so transparent areas blur without dark fringes.
        frostPixels.rewind();
        frostSource.copyPixelsToBuffer(frostPixels);
        frostPixels.rewind();
        frostPixels.get(frostBytes);
        for (int channel = 0; channel < 4; channel++) {
            for (int i = 0; i < frostChannel.length; i++) frostChannel[i] = frostBytes[i * 4 + channel] & 0xff;
            for (int pass = 0; pass < FROST_PASSES; pass++) {
                boxBlur(frostChannel, frostScratch, FROST_W, FROST_H, 1, FROST_W);
                boxBlur(frostScratch, frostChannel, FROST_H, FROST_W, FROST_W, 1);
            }
            for (int i = 0; i < frostChannel.length; i++) frostBytes[i * 4 + channel] = (byte) frostChannel[i];
        }
        frostPixels.rewind();
        frostPixels.put(frostBytes);
        frostPixels.rewind();
        frostBitmaps.get(slot).copyPixelsFromBuffer(frostPixels);
        return frostShaders.get(slot);
    }

    /**
     * Box blur along lines of {@code length} values {@code step} apart; there are {@code lines}
     * lines, {@code stride} apart. Edges repeat the last value.
     */
    private static void boxBlur(int[] in, int[] out, int length, int lines, int step, int stride) {
        final int size = 2 * FROST_RADIUS + 1;
        for (int line = 0; line < lines; line++) {
            final int start = line * stride;
            int sum = 0;
            for (int k = -FROST_RADIUS; k <= FROST_RADIUS; k++) sum += in[start + Math.max(0, Math.min(length - 1, k)) * step];
            for (int i = 0; i < length; i++) {
                out[start + i * step] = sum / size;
                sum += in[start + Math.min(length - 1, i + FROST_RADIUS + 1) * step]
                        - in[start + Math.max(0, i - FROST_RADIUS) * step];
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Hover lift

    /** Panel rect of a liftable element in the current view (whether hovered or not), or null. */
    private RectF elementRect(int target) {
        if (inBrowser()) {
            final Level level = top();
            if (target >= 0 && target < level.shown.size()) {
                final RectF tile = tileRect(level, target);
                // Only whole tiles: a raised copy would overhang the grid's clipping.
                return tile.top >= CONTENT_T - 8 && tile.bottom <= CONTENT_B ? tile : null;
            }
            switch (target) {
                case TARGET_BACK: return BACK_BUTTON;
                case TARGET_REFRESH: return REFRESH_BUTTON;
                case TARGET_ORDER: return ORDER_BUTTON;
                case TARGET_RECENTER: return RECENTER_BUTTON;
                default: return null;
            }
        }
        return overlay && target >= 0 && target < BUTTON_COUNT && buttonEnabled(target) ? BUTTONS[target] : null;
    }

    /** Identity of an element in the current view; changes when the folder or view changes. */
    private int liftId(int target) {
        // Non-negative (negative means "no element"), and distinct between folders and the overlay.
        return inBrowser() ? ((top().id & 0x3fff) << 16) | (target & 0xffff) : 0x40000000 + target;
    }

    private boolean isLifted(int target) {
        for (LiftSlot slot : liftSlots) {
            if (slot.id >= 0 && slot.raised && slot.target == target && slot.id == liftId(target)) return true;
        }
        return false;
    }

    /** Raises the hovered element and lets the previously hovered one settle back down. */
    private void updateLiftSlots() {
        final long now = SystemClock.uptimeMillis();
        final boolean hoverLiftable = popup == null && slider == SLIDER_NONE && !((keyboardOpen || form != null) && inBrowser())
                && pointerX >= 0 && elementRect(hover) != null;
        final int hoverId = hoverLiftable ? liftId(hover) : -1;
        LiftSlot rising = null;
        for (LiftSlot slot : liftSlots) {
            if (slot.id >= 0 && slot.raised) {
                if (slot.id == hoverId) {
                    rising = slot;
                } else {
                    slot.raised = false;
                    slot.settleStart = now;
                    handler.postDelayed(this::invalidate, SETTLE_MS + 20);
                }
            }
        }
        if (hoverId >= 0 && rising == null) {
            // Prefer the slot already holding this element (it rises again from where it is), then
            // an empty slot, then whichever has been settling longest.
            LiftSlot chosen = null;
            for (LiftSlot slot : liftSlots) if (slot.id == hoverId) chosen = slot;
            for (LiftSlot slot : liftSlots) if (chosen == null && slot.id < 0) chosen = slot;
            if (chosen == null) {
                chosen = liftSlots[0].settleStart <= liftSlots[1].settleStart ? liftSlots[0] : liftSlots[1];
            }
            chosen.id = hoverId;
            chosen.target = hover;
            chosen.raised = true;
        }
        for (LiftSlot slot : liftSlots) {
            if (slot.id < 0 || slot.raised) continue;
            final boolean stale = slot.id != liftId(slot.target) || elementRect(slot.target) == null;
            if (stale || now - slot.settleStart > SETTLE_MS) slot.id = -1;
        }
    }

    /** Draws each raised or settling element into its slot of the strip below the panel area. */
    private void drawLiftStrip(Canvas canvas) {
        for (int i = 0; i < LIFT_SLOTS; i++) {
            final LiftSlot slot = liftSlots[i];
            if (slot.id < 0) continue;
            final RectF rect = elementRect(slot.target);
            canvas.save();
            canvas.clipRect(i * LIFT_SIZE, PANEL_H, (i + 1) * LIFT_SIZE, PANEL_H + LIFT_SIZE);
            canvas.translate(i * LIFT_SIZE + LIFT_PAD - rect.left, PANEL_H + LIFT_PAD - rect.top);
            drawLiftedElement(canvas, slot.target, rect, slot.raised);
            canvas.restore();
        }
    }

    private void sendLifts() {
        for (int i = 0; i < LIFT_SLOTS; i++) {
            final LiftSlot slot = liftSlots[i];
            final int index = i, id = slot.id;
            final boolean raised = slot.raised;
            final RectF rect = id >= 0 ? elementRect(slot.target) : new RectF();
            final float left = rect.left - LIFT_PAD, top = rect.top - LIFT_PAD;
            final float right = rect.right + LIFT_PAD, bottom = rect.bottom + LIFT_PAD;
            vr(() -> activity.nativeSetLift(index, id, raised, left, top, right, bottom));
        }
    }

    /**
     * Draws a raised element (into the lift strip) on glass of its own so it reads as an object.
     * Once the pointer has left ({@code hovered} false) it keeps its normal look while it sinks back,
     * so the hover highlight goes away at once instead of when it lands.
     */
    private void drawLiftedElement(Canvas canvas, int target, RectF rect, boolean hovered) {
        if (inBrowser()) {
            if (target >= 0 && target < top().shown.size()) {
                if (hovered) drawGlass(canvas, rect, TILE_RADIUS, RAISED);
                drawTile(canvas, top().shown.get(target), rect, hovered);
            } else {
                if (hovered) drawGlass(canvas, rect, rect.height() / 2, RAISED);
                drawIconButton(canvas, rect, toolbarIcon(target), hovered, true);
            }
        } else {
            drawBarButton(canvas, target, status(), hovered);
        }
    }

    /** Where a raised element normally sits. */
    private void drawLiftShadow(Canvas canvas, RectF rect, float corner) {
        fill.setColor(Color.argb(70, 0, 0, 0));
        canvas.drawRoundRect(rect.left + 6, rect.top + 6, rect.right - 6, rect.bottom - 6, corner, corner, fill);
    }

    // ------------------------------------------------------------------------------------------
    // Tooltips

    /** The tooltip to draw this frame, or null; also starts the delay when the hover changes. */
    private Layer tooltip() {
        final long now = SystemClock.uptimeMillis();
        if (hover != tooltipTarget) {
            tooltipTarget = hover;
            hoverSince = now;
            if (hover != TARGET_NONE) handler.postDelayed(this::invalidate, TOOLTIP_DELAY_MS + 20);
            return null;
        }
        if (hover == TARGET_NONE || now - hoverSince < TOOLTIP_DELAY_MS || draggingSlider || draggingScrollbar) return null;
        final String text = tooltipText(hover);
        final RectF anchor = targetRect(hover);
        if (text == null || anchor == null) return null;
        return canvas -> drawTooltip(canvas, text, anchor);
    }

    private void drawTooltip(Canvas canvas, String text, RectF anchor) {
        final CharSequence shown = TextUtils.ellipsize(text, tooltipPaint, 1000, TextUtils.TruncateAt.END);
        final float width = tooltipPaint.measureText(shown, 0, shown.length()) + 36, height = 54;
        final float left = Math.max(12, Math.min(W - 12 - width, anchor.centerX() - width / 2));
        float top = anchor.top - 16 - height;
        if (top < 8) top = anchor.bottom + 16;
        drawGlass(canvas, new RectF(left, top, left + width, top + height), height / 2, MENU);
        canvas.drawText(shown, 0, shown.length(), left + 18, top + height / 2 + 9, tooltipPaint);
    }

    private RectF targetRect(int target) {
        if (inBrowser()) {
            final Level level = top();
            if (target >= 0 && target < level.shown.size()) return tileRect(level, target);
            if (target >= TARGET_SIDEBAR && target < TARGET_SIDEBAR + root().items.size()) return sidebarRow(target - TARGET_SIDEBAR);
            if (target >= TARGET_PLACE && target < TARGET_PLACE + places.size()) return libraryRow(target - TARGET_PLACE);
            if (target >= TARGET_SERVER_EDIT && target < TARGET_SERVER_EDIT + root().items.size()) {
                return serverEditButton(sidebarRow(target - TARGET_SERVER_EDIT));
            }
            if (target >= TARGET_CRUMB && target < TARGET_CRUMB + stack.size()) {
                for (Crumb crumb : crumbs()) if (TARGET_CRUMB + crumb.level == target) return crumb.rect;
                return null;
            }
            switch (target) {
                case TARGET_BACK: return BACK_BUTTON;
                case TARGET_REFRESH: return REFRESH_BUTTON;
                case TARGET_SORT: return SORT_BUTTON;
                case TARGET_SEARCH: return SEARCH_FIELD;
                case TARGET_ORDER: return ORDER_BUTTON;
                case TARGET_RECENTER: return RECENTER_BUTTON;
                case TARGET_RESCAN: return RESCAN_ROW;
                case TARGET_ADD_SERVER: return ADD_SERVER_ROW;
                default: return null;
            }
        }
        return target >= 0 && target < BUTTON_COUNT ? BUTTONS[target] : null;
    }

    private String tooltipText(int target) {
        if (inBrowser()) {
            final Level level = top();
            if (target >= 0 && target < level.shown.size()) {
                final Entry entry = level.shown.get(target);
                final String detail = entry.detail();
                return detail.isEmpty() ? entry.title : entry.title + "  —  " + detail;
            }
            if (target >= TARGET_SIDEBAR && target < TARGET_SIDEBAR + root().items.size()) {
                return root().items.get(target - TARGET_SIDEBAR).detail();
            }
            if (target >= TARGET_PLACE && target < TARGET_PLACE + places.size()) return places.get(target - TARGET_PLACE).detail();
            if (target >= TARGET_CRUMB && target < TARGET_CRUMB + stack.size()) return "Go to " + stack.get(target - TARGET_CRUMB).title;
            if (target >= TARGET_SERVER_EDIT && target < TARGET_SERVER_EDIT + root().items.size()) {
                return root().items.get(target - TARGET_SERVER_EDIT).serverSettings.saved ? "Edit this server" : "Sign in and save this server";
            }
            switch (target) {
                case TARGET_BACK: return stack.size() > 1 ? "Back" : library ? "Back to the video" : null;
                case TARGET_REFRESH: return "Refresh this folder";
                case TARGET_SORT: return "Choose how to sort";
                case TARGET_SEARCH: return "Search this folder";
                case TARGET_ORDER: return descending ? "Sort ascending" : "Sort descending";
                case TARGET_RECENTER: return "Recenter the view";
                case TARGET_RESCAN: return "Search the network for media servers";
                case TARGET_ADD_SERVER: return "Add a Windows share, NAS or other SMB or NFS server";
                default: return null;
            }
        }
        final MainActivity.PlayerStatus status = status();
        switch (target) {
            case BUTTON_BACK: return "Back 30 seconds";
            case BUTTON_PLAY: return status != null && status.paused ? "Play" : "Pause";
            case BUTTON_FORWARD: return "Forward 30 seconds";
            case BUTTON_PREVIOUS: return hasAdjacent(-1) ? "Previous: " + playlist.get(playlist.indexOf(playingEntry) - 1).title : null;
            case BUTTON_NEXT: return hasAdjacent(1) ? "Next: " + playlist.get(playlist.indexOf(playingEntry) + 1).title : null;
            case BUTTON_VOLUME: return "Volume";
            case BUTTON_TRACKS: return "Audio track and subtitles";
            case BUTTON_SETTINGS: return "Picture, sound and playback settings";
            case BUTTON_LIBRARY: return "Browse the library";
            case BUTTON_RECENTER: return "Recenter the view";
            case BUTTON_STOP: return "Stop playback";
            default: return null;
        }
    }

    private void drawBrowser(Canvas canvas) {
        final Level level = top();

        // One glass window with a darker rounded sidebar pane inside, like visionOS.
        drawGlass(canvas, WINDOW_RECT, WINDOW_RADIUS, WINDOW);
        fill.setColor(SIDEBAR);
        canvas.drawRoundRect(14, TOOLBAR_H, SIDEBAR_W - 6, H - STATUS_H, 40, 40, fill);

        drawToolbar(canvas, level);
        drawSidebar(canvas);
        drawGrid(canvas, level);
        drawStatusBar(canvas, level);
        drawInfoPane(canvas);
    }

    /**
     * Clock and battery under the window or the playback bar; while the library is open over a
     * playing video, a button back to it as well.
     */
    private void drawInfoPane(Canvas canvas) {
        if (library) {
            drawGlass(canvas, RETURN_PANE, RETURN_PANE.height() / 2, WINDOW);
            if (hover == TARGET_RETURN) {
                fill.setColor(HOVER_FILL);
                canvas.drawRoundRect(RETURN_PANE, RETURN_PANE.height() / 2, RETURN_PANE.height() / 2, fill);
            }
            final float icon = 40, x = RETURN_PANE.left + 30;
            drawIcon(canvas, "media-playback-start", new RectF(x, RETURN_PANE.centerY() - icon / 2, x + icon,
                    RETURN_PANE.centerY() + icon / 2), bitmapPaint);
            drawText(canvas, "Back to " + playingTitle, x + icon + 18, RETURN_PANE.centerY() + 11,
                    RETURN_PANE.right - 30 - (x + icon + 18), buttonPaint);
        }

        drawGlass(canvas, INFO_PANE, INFO_PANE.height() / 2, WINDOW);
        final String time = timeFormat.format(new Date());
        final String percent = batteryPercent >= 0 ? batteryPercent + "%" : "";
        final float bodyW = 46, bodyH = 24, nub = 5, gap = 36, textGap = 12;
        final float timeW = buttonPaint.measureText(time), percentW = statusPaint.measureText(percent);
        float x = INFO_PANE.centerX() - (timeW + gap + bodyW + nub + textGap + percentW) / 2;
        final float baseline = INFO_PANE.centerY() + 11;
        canvas.drawText(time, x, baseline, buttonPaint);
        x += timeW + gap;
        if (batteryPercent < 0) return;
        // Battery outline with its level filled in: red when low, green while charging.
        final float top = INFO_PANE.centerY() - bodyH / 2;
        stroke.setColor(MUTED);
        stroke.setStrokeWidth(3);
        canvas.drawRoundRect(x, top, x + bodyW, top + bodyH, 6, 6, stroke);
        fill.setColor(MUTED);
        canvas.drawRoundRect(x + bodyW + 1, top + 7, x + bodyW + nub, top + bodyH - 7, 2, 2, fill);
        fill.setColor(charging ? Color.rgb(110, 220, 120) : batteryPercent <= 15 ? Color.rgb(255, 90, 80) : TEXT);
        canvas.drawRoundRect(x + 5, top + 5, x + 5 + (bodyW - 10) * batteryPercent / 100f, top + bodyH - 5, 3, 3, fill);
        canvas.drawText(percent, x + bodyW + nub + textGap, INFO_PANE.centerY() + 9, statusPaint);
    }

    private void drawKeyboard(Canvas canvas) {
        if (form != null && formField >= 0) drawEditBox(canvas);
        drawGlass(canvas, KEYBOARD, 48, MENU);
        for (int i = 0; i < KEY_RECTS.size(); i++) {
            final RectF key = KEY_RECTS.get(i);
            final String label = keyLabel(i);
            final boolean action = i >= CHARACTER_KEYS;
            final boolean on = KEY_SHIFT.equals(label) && keyboardShift;
            fill.setColor(hover == TARGET_KEY + i ? HOVER_FILL : on ? Color.argb(110, 255, 255, 255) : action ? FIELD : BUTTON);
            canvas.drawRoundRect(key, 26, 26, fill);
            final float width = keyPaint.measureText(label);
            canvas.drawText(label, key.centerX() - width / 2, key.centerY() + 14, keyPaint);
        }
    }

    /** The form field being typed into, above the keyboard (the keyboard covers the form). */
    private void drawEditBox(Canvas canvas) {
        drawGlass(canvas, EDIT_BOX, EDIT_BOX.height() / 2, MENU);
        final String label = form.label(formField) + ":";
        canvas.drawText(label, EDIT_BOX.left + 44, EDIT_BOX.centerY() + 12, statusPaint);
        final float x = EDIT_BOX.left + 64 + statusPaint.measureText(label);
        drawTextEnd(canvas, form.values[formField] + "|", x, EDIT_BOX.centerY() + 13, EDIT_BOX.right - 44 - x, keyPaint);
    }

    private void drawServerForm(Canvas canvas) {
        drawGlass(canvas, FORM_BOX, 48, MENU);
        final String type = form.nfs ? "NFS" : "SMB";
        final String title = form.original.saved ? "Edit " + type + " server" : "Add server";
        canvas.drawText(title, FORM_BOX.left + 50, FORM_BOX.top + 84, messagePaint);
        if (!form.original.saved) {
            drawFormButton(canvas, FORM_TYPE_SMB, "SMB", TARGET_FORM_SMB, !form.nfs);
            drawFormButton(canvas, FORM_TYPE_NFS, "NFS", TARGET_FORM_NFS, form.nfs);
        }
        final String note = form.busy ? "Connecting…" : form.error != null ? form.error
                : form.nfs ? "NFS 3. The export must allow unprivileged ports (“insecure” on Linux)."
                : "The password is stored unencrypted on the phone.";
        drawText(canvas, note, FORM_BOX.left + 50, FORM_BOX.top + 128, FORM_BOX.width() - 100,
                form.error != null && !form.busy ? buttonPaint : statusPaint);
        for (int i = 0; i < form.fieldCount(); i++) {
            final RectF field = ServerForm.field(i);
            canvas.drawText(form.label(i), FORM_BOX.left + 50, field.centerY() + 11, buttonPaint);
            final boolean hovered = hover == TARGET_FORM_FIELD + i;
            fill.setColor(hovered || formField == i ? HOVER_FILL : FIELD);
            canvas.drawRoundRect(field, field.height() / 2, field.height() / 2, fill);
            final String value = form.values[i];
            final boolean empty = value.isEmpty();
            final String hint = form.nfs && i == 2 ? NFS_EXPORT_HINT : FORM_HINTS[i];
            final String shown = empty ? hint : i == 4 ? masked(value.length()) : value;
            drawText(canvas, shown, field.left + 30, field.centerY() + 12, field.width() - 60, empty ? statusPaint : addressPaint);
        }
        drawFormButton(canvas, FORM_SAVE, form.error != null ? "Save anyway" : "Save", TARGET_FORM_SAVE, true);
        drawFormButton(canvas, FORM_CANCEL, "Cancel", TARGET_FORM_CANCEL, false);
        if (form.original.saved) drawFormButton(canvas, FORM_REMOVE, "Remove", TARGET_FORM_REMOVE, false);
    }

    private static String masked(int length) {
        final char[] dots = new char[length];
        java.util.Arrays.fill(dots, '•');
        return new String(dots);
    }

    private void drawFormButton(Canvas canvas, RectF rect, String label, int target, boolean primary) {
        fill.setColor(hover == target ? HOVER_FILL : primary ? Color.argb(70, 255, 255, 255) : BUTTON);
        canvas.drawRoundRect(rect, rect.height() / 2, rect.height() / 2, fill);
        canvas.drawText(label, rect.centerX() - buttonPaint.measureText(label) / 2, rect.centerY() + 11, buttonPaint);
    }

    private String recenterMessage() {
        final long seconds = Math.max(1, (recenterAt - SystemClock.uptimeMillis() + 999) / 1000);
        return "Look where you want the view centered… " + seconds;
    }

    private void drawMessage(Canvas canvas, String message) {
        final RectF box = new RectF(524, 520, W - 524, 720);
        drawGlass(canvas, box, 48, MENU);
        final StaticLayout layout = layout(message, messagePaint, (int) box.width() - 80, 3, Layout.Alignment.ALIGN_CENTER);
        canvas.save();
        canvas.translate(box.left + 40, box.centerY() - layout.getHeight() / 2f);
        layout.draw(canvas);
        canvas.restore();
    }

    /** A glass slab: translucent fill plus a soft specular rim, brighter along the top edge. */
    private void drawGlass(Canvas canvas, RectF rect, float radius, int color) {
        if (color == MENU && frost != null) {
            // A floating pane: replace what is under it with its blurred copy first.
            frostPaint.setShader(frost);
            canvas.drawRoundRect(rect, radius, radius, frostPaint);
        }
        fill.setColor(color);
        canvas.drawRoundRect(rect, radius, radius, fill);
        rimPaint.setShader(rimGradient(rect.top, rect.bottom));
        final float inset = rimPaint.getStrokeWidth() / 2;
        canvas.drawRoundRect(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset,
                radius - inset, radius - inset, rimPaint);
    }

    /** Rim gradients are reused per vertical span instead of being allocated every frame. */
    private LinearGradient rimGradient(float top, float bottom) {
        final long key = ((long) Float.floatToIntBits(top) << 32) | (Float.floatToIntBits(bottom) & 0xffffffffL);
        LinearGradient gradient = rimGradients.get(key);
        if (gradient == null) {
            gradient = new LinearGradient(0, top, 0, bottom, Color.argb(120, 255, 255, 255),
                    Color.argb(18, 255, 255, 255), Shader.TileMode.CLAMP);
            if (rimGradients.size() > 64) rimGradients.clear();
            rimGradients.put(key, gradient);
        }
        return gradient;
    }

    private void drawToolbar(Canvas canvas, Level level) {
        drawToolbarButton(canvas, TARGET_BACK, BACK_BUTTON, stack.size() > 1 || library);
        drawToolbarButton(canvas, TARGET_REFRESH, REFRESH_BUTTON, true);

        fill.setColor(FIELD);
        canvas.drawRoundRect(ADDRESS, ADDRESS.height() / 2, ADDRESS.height() / 2, fill);
        stroke.setColor(BORDER);
        stroke.setStrokeWidth(2);
        canvas.drawRoundRect(ADDRESS, ADDRESS.height() / 2, ADDRESS.height() / 2, stroke);
        drawIcon(canvas, "network-workgroup", new RectF(ADDRESS.left + 18, ADDRESS.centerY() - 26,
                ADDRESS.left + 70, ADDRESS.centerY() + 26), bitmapPaint);

        final List<Crumb> crumbs = crumbs();
        for (int i = 0; i < crumbs.size(); i++) {
            final Crumb crumb = crumbs.get(i);
            if (hover == TARGET_CRUMB + crumb.level) {
                fill.setColor(HOVER_FILL);
                canvas.drawRoundRect(crumb.rect, crumb.rect.height() / 2, crumb.rect.height() / 2, fill);
            }
            drawText(canvas, crumb.text, crumb.rect.left + CRUMB_PAD, ADDRESS.centerY() + 12,
                    crumb.rect.width() - 2 * CRUMB_PAD, addressPaint);
            if (i < crumbs.size() - 1) {
                final float cx = crumb.rect.right + CRUMB_SEPARATOR / 2;
                drawIcon(canvas, "go-next", new RectF(cx - 14, ADDRESS.centerY() - 14, cx + 14, ADDRESS.centerY() + 14), dimmedPaint);
            }
        }

        // Search field: shows the query (or a placeholder) and opens the keyboard.
        final Level searched = top();
        final boolean searching = keyboardOpen && formField < 0;
        final boolean searchActive = hover == TARGET_SEARCH || searching;
        fill.setColor(searchActive ? HOVER_FILL : FIELD);
        canvas.drawRoundRect(SEARCH_FIELD, SEARCH_FIELD.height() / 2, SEARCH_FIELD.height() / 2, fill);
        drawIcon(canvas, "edit-find", new RectF(SEARCH_FIELD.left + 22, SEARCH_FIELD.centerY() - 20,
                SEARCH_FIELD.left + 62, SEARCH_FIELD.centerY() + 20), searched.query.isEmpty() ? dimmedPaint : bitmapPaint);
        final String searchText = searched.query.isEmpty() ? "Search" : searched.query + (searching ? "|" : "");
        drawText(canvas, searchText, SEARCH_FIELD.left + 78, SEARCH_FIELD.centerY() + 12, SEARCH_FIELD.width() - 100,
                searched.query.isEmpty() ? statusPaint : addressPaint);

        fill.setColor(hover == TARGET_SORT ? HOVER_FILL : FIELD);
        canvas.drawRoundRect(SORT_BUTTON, SORT_BUTTON.height() / 2, SORT_BUTTON.height() / 2, fill);
        stroke.setColor(hover == TARGET_SORT ? ACCENT : BORDER);
        canvas.drawRoundRect(SORT_BUTTON, SORT_BUTTON.height() / 2, SORT_BUTTON.height() / 2, stroke);
        drawText(canvas, "Sort by: " + sort.label, SORT_BUTTON.left + 26, SORT_BUTTON.centerY() + 12,
                SORT_BUTTON.width() - 40, addressPaint);
        drawToolbarButton(canvas, TARGET_ORDER, ORDER_BUTTON, true);
        drawToolbarButton(canvas, TARGET_RECENTER, RECENTER_BUTTON, true);
    }

    private void drawToolbarButton(Canvas canvas, int target, RectF rect, boolean enabled) {
        if (isLifted(target)) drawLiftShadow(canvas, rect, rect.height() / 2);
        else drawIconButton(canvas, rect, toolbarIcon(target), hover == target, enabled);
    }

    private String toolbarIcon(int target) {
        switch (target) {
            case TARGET_BACK: return "go-previous";
            case TARGET_REFRESH: return "view-refresh";
            case TARGET_ORDER: return descending ? "view-sort-descending" : "view-sort-ascending";
            default: return "crosshairs";
        }
    }

    private void drawIconButton(Canvas canvas, RectF rect, String icon, boolean hovered, boolean enabled) {
        fill.setColor(hovered ? HOVER_FILL : FIELD);
        canvas.drawCircle(rect.centerX(), rect.centerY(), rect.height() / 2, fill);
        final float size = 44;
        drawIcon(canvas, icon, new RectF(rect.centerX() - size / 2, rect.centerY() - size / 2,
                rect.centerX() + size / 2, rect.centerY() + size / 2), enabled ? bitmapPaint : dimmedPaint);
    }

    private void drawIcon(Canvas canvas, String name, RectF rect, Paint paint) {
        final Bitmap bitmap = icons.get(name);
        if (bitmap != null) canvas.drawBitmap(bitmap, null, rect, paint);
    }

    private void drawSidebar(Canvas canvas) {
        canvas.drawText("LIBRARY", 36, TOOLBAR_H + 64, headerPaint);
        for (int i = 0; i < places.size(); i++) {
            final Entry place = places.get(i);
            final RectF row = libraryRow(i);
            drawSidebarRow(canvas, row, row, place.icon, place.title, currentServer == place, hover == TARGET_PLACE + i);
        }
        final float networkHeader = networkHeaderY();
        canvas.drawText("NETWORK", 36, networkHeader, headerPaint);
        final List<Entry> servers = root().items;
        if (root().loading) {
            drawText(canvas, "Searching…", 36, networkHeader + 70, SIDEBAR_W - 60, statusPaint);
        } else if (servers.isEmpty()) {
            drawText(canvas, "No servers", 36, networkHeader + 70, SIDEBAR_W - 60, statusPaint);
        }
        for (int i = 0; i < servers.size(); i++) {
            final RectF row = sidebarRow(i);
            if (row.bottom > ADD_SERVER_ROW.top) break;
            final Entry server = servers.get(i);
            final boolean editable = server.serverSettings != null;
            final boolean editHovered = hover == TARGET_SERVER_EDIT + i;
            drawSidebarRow(canvas, editable ? new RectF(row.left, row.top, row.right - 80, row.bottom) : row, row,
                    "network-workgroup", server.title, sameServer(server, currentServer), hover == TARGET_SIDEBAR + i);
            if (editable) {
                final RectF button = serverEditButton(row);
                if (editHovered) {
                    fill.setColor(HOVER_FILL);
                    canvas.drawCircle(button.centerX(), button.centerY(), button.height() / 2, fill);
                }
                drawIcon(canvas, server.serverSettings.saved ? "document-edit" : "list-add",
                        insetToAspect(button, 0.6f, 1), editHovered || hover == TARGET_SIDEBAR + i ? bitmapPaint : dimmedPaint);
            }
        }

        if (hover == TARGET_ADD_SERVER) {
            fill.setColor(HOVER_FILL);
            canvas.drawRoundRect(ADD_SERVER_ROW, ADD_SERVER_ROW.height() / 2, ADD_SERVER_ROW.height() / 2, fill);
        }
        drawIcon(canvas, "list-add", new RectF(ADD_SERVER_ROW.left + 26, ADD_SERVER_ROW.centerY() - 20,
                ADD_SERVER_ROW.left + 66, ADD_SERVER_ROW.centerY() + 20), bitmapPaint);
        canvas.drawText("Add server", ADD_SERVER_ROW.left + 84, ADD_SERVER_ROW.centerY() + 11, sidebarPaint);

        if (hover == TARGET_RESCAN) {
            fill.setColor(HOVER_FILL);
            canvas.drawRoundRect(RESCAN_ROW, RESCAN_ROW.height() / 2, RESCAN_ROW.height() / 2, fill);
        }
        drawIcon(canvas, "view-refresh", new RectF(RESCAN_ROW.left + 26, RESCAN_ROW.centerY() - 20,
                RESCAN_ROW.left + 66, RESCAN_ROW.centerY() + 20), bitmapPaint);
        canvas.drawText("Rescan network", RESCAN_ROW.left + 84, RESCAN_ROW.centerY() + 11, sidebarPaint);
    }

    /** A sidebar row; its text stays within {@code content}, its highlight fills {@code row}. */
    private void drawSidebarRow(Canvas canvas, RectF content, RectF row, String icon, String title, boolean selected,
                                boolean hovered) {
        if (selected || hovered) {
            fill.setColor(selected ? Color.argb(46, 255, 255, 255) : HOVER_FILL);
            canvas.drawRoundRect(row, row.height() / 2, row.height() / 2, fill);
        }
        if (selected) {
            fill.setColor(ACCENT);
            canvas.drawRoundRect(new RectF(row.left, row.top + 20, row.left + 6, row.bottom - 20), 3, 3, fill);
        }
        drawIcon(canvas, icon, new RectF(row.left + 18, row.centerY() - 26, row.left + 70, row.centerY() + 26), bitmapPaint);
        drawText(canvas, title, row.left + 84, row.centerY() + 11, content.right - row.left - 100, sidebarPaint);
    }

    private void drawGrid(Canvas canvas, Level level) {
        final RectF content = new RectF(CONTENT_L, CONTENT_T, CONTENT_R, CONTENT_B);
        String message = null;
        if (level.loading) message = stack.size() == 1 ? "Searching the network for media servers…" : "Loading…";
        else if (level.error != null) message = "Could not open this folder: " + level.error;
        else if (level.shown.isEmpty() && !level.query.isEmpty()) {
            message = "Nothing here matches “" + level.query + "”";
        } else if (level.shown.isEmpty() && level.keepOrder) {
            message = "No videos watched yet";
        } else if (level.shown.isEmpty()) {
            message = stack.size() == 1
                    ? "No media servers found. DLNA and most SMB servers appear automatically; add others with “Add SMB server”."
                    : "This folder has no videos";
        }
        if (message != null) {
            final StaticLayout layout = layout(message, messagePaint, (int) (content.width() - 200), 4, Layout.Alignment.ALIGN_CENTER);
            canvas.save();
            canvas.translate(content.left + 100, content.centerY() - layout.getHeight() / 2f);
            layout.draw(canvas);
            canvas.restore();
            if (signInOffered(level)) {
                drawFormButton(canvas, SIGN_IN_BUTTON, currentServer.serverSettings.saved ? "Edit server…" : "Sign in…",
                        TARGET_SIGN_IN, true);
            }
            return;
        }

        canvas.save();
        canvas.clipRect(content.left - 8, content.top - 8, content.right + 8, content.bottom);
        final int first = (int) (level.scroll / ROW_PITCH) * COLUMNS;
        final int last = Math.min(level.shown.size(), ((int) ((level.scroll + VIEWPORT_H) / ROW_PITCH) + 1) * COLUMNS);
        for (int i = first; i < last; i++) {
            if (isLifted(i)) drawLiftShadow(canvas, tileRect(level, i), TILE_RADIUS);
            else drawTile(canvas, level.shown.get(i), tileRect(level, i), i == hover);
        }
        canvas.restore();

        if (maxScroll(level) > 0) {
            final boolean active = hover == TARGET_SCROLLBAR || draggingScrollbar;
            fill.setColor(Color.argb(active ? 90 : 40, 255, 255, 255));
            canvas.drawRoundRect(SCROLL_TRACK, 9, 9, fill);
            fill.setColor(active ? ACCENT : Color.argb(120, 255, 255, 255));
            canvas.drawRoundRect(scrollThumb(level), 9, 9, fill);
        }
    }

    private void drawTile(Canvas canvas, Entry entry, RectF tile, boolean hovered) {
        if (hovered) {
            fill.setColor(HOVER_FILL);
            canvas.drawRoundRect(tile, TILE_RADIUS, TILE_RADIUS, fill);
            stroke.setColor(BORDER);
            stroke.setStrokeWidth(2);
            canvas.drawRoundRect(tile, TILE_RADIUS, TILE_RADIUS, stroke);
        }
        final RectF thumb = new RectF(tile.left + TILE_PAD, tile.top + TILE_PAD, tile.right - TILE_PAD, tile.top + TILE_PAD + THUMB_H);
        switch (entry.kind) {
            case SERVER: drawIcon(canvas, "network-workgroup", insetToAspect(thumb, 0.95f, 1), bitmapPaint); break;
            case FOLDER: drawIcon(canvas, "folder", insetToAspect(thumb, 0.95f, 1), bitmapPaint); break;
            case VIDEO: drawVideoThumbnail(canvas, entry, thumb); break;
        }

        final TileText text = tileText(entry, thumb.width());
        canvas.save();
        canvas.translate(thumb.left, thumb.bottom + 12);
        text.title.draw(canvas);
        canvas.restore();
        canvas.drawText(text.detail, 0, text.detail.length(), thumb.centerX(), tile.bottom - 14, centeredDetailPaint);
    }

    /** Per-entry text layout, cached so scrolling does not re-measure every tile each frame. */
    private static final class TileText {
        StaticLayout title;
        String detailSource;
        CharSequence detail;
        int mode;
        String badge;
        float badgeWidth;
        // Thumbnail shader, rebuilt only when the thumbnail bitmap changes (not every frame).
        Bitmap shaderBitmap;
        BitmapShader shader;
        Rect shaderSource;
    }

    private TileText tileText(Entry entry, float width) {
        TileText text = tileTexts.get(entry);
        if (text == null) {
            text = new TileText();
            text.title = layout(entry.title, tilePaint, (int) width, 2, Layout.Alignment.ALIGN_CENTER);
            final int saved = viewModes.get(entry.thumbnailKey);
            final int guessed = saved >= 0 ? saved : VideoMode.guess(entry.title);
            text.mode = guessed >= 0 ? guessed : VideoMode.make(VideoMode.FLAT, VideoMode.MONO);
            if (entry.kind == Entry.Kind.VIDEO && text.mode != VideoMode.make(VideoMode.FLAT, VideoMode.MONO)) {
                String badge = VideoMode.projection(text.mode) == VideoMode.FLAT ? "" : VideoMode.projectionName(text.mode);
                if (VideoMode.stereo(text.mode) != VideoMode.MONO) badge = (badge + " 3D").trim();
                text.badge = badge;
                text.badgeWidth = badgePaint.measureText(badge) + 20;
            }
            tileTexts.put(entry, text);
        }
        final String detail = entry.detail();  // changes when a duration arrives
        if (!detail.equals(text.detailSource)) {
            text.detailSource = detail;
            text.detail = TextUtils.ellipsize(detail, centeredDetailPaint, width, TextUtils.TruncateAt.END);
        }
        return text;
    }

    private void drawVideoThumbnail(Canvas canvas, Entry entry, RectF rect) {
        final TileText text = tileText(entry, rect.width());
        final Bitmap bitmap = thumbnails.get(entry);
        if (bitmap != null) {
            // Rounded corners through a bitmap shader: cheap on the GPU, unlike clipping.
            if (text.shaderBitmap != bitmap) {
                text.shaderBitmap = bitmap;
                text.shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                text.shaderSource = previewSource(bitmap, text.mode, rect.width() / rect.height());
            }
            thumbnailRect.set(text.shaderSource);
            thumbnailMatrix.setRectToRect(thumbnailRect, rect, Matrix.ScaleToFit.FILL);
            text.shader.setLocalMatrix(thumbnailMatrix);
            thumbnailPaint.setShader(text.shader);
            canvas.drawRoundRect(rect, 18, 18, thumbnailPaint);
        } else {
            // Generic video icon while the thumbnail loads.
            fill.setColor(PLACEHOLDER);
            canvas.drawRoundRect(rect, 18, 18, fill);
            drawIcon(canvas, "video-x-generic", insetToAspect(rect, 0.7f, 1), bitmapPaint);
        }
        if (text.badge != null) {
            fill.setColor(ACCENT);
            canvas.drawRoundRect(rect.left + 10, rect.top + 10, rect.left + 10 + text.badgeWidth, rect.top + 44, 17, 17, fill);
            canvas.drawText(text.badge, rect.left + 20, rect.top + 35, badgePaint);
        }
        // Partly watched: how far along, as a bar across the bottom of the thumbnail.
        final float progress = positions.progress(entry.thumbnailKey);
        if (progress > 0) {
            final float left = rect.left + 14, right = rect.right - 14, bottom = rect.bottom - 10;
            fill.setColor(Color.argb(140, 0, 0, 0));
            canvas.drawRoundRect(left, bottom - 8, right, bottom, 4, 4, fill);
            fill.setColor(ACCENT);
            canvas.drawRoundRect(left, bottom - 8, left + (right - left) * progress, bottom, 4, 4, fill);
        }
    }

    /**
     * Part of a video frame to show as a preview: one eye for stereo, the forward view for
     * 180°/360°, then center-cropped to the tile aspect.
     */
    private static Rect previewSource(Bitmap bitmap, int mode, float aspect) {
        float left = 0, top = 0, right = bitmap.getWidth(), bottom = bitmap.getHeight();
        if (VideoMode.stereo(mode) == VideoMode.SBS) right /= 2;
        else if (VideoMode.stereo(mode) == VideoMode.TB) bottom /= 2;
        final int projection = VideoMode.projection(mode);
        final float keep = projection == VideoMode.P360 ? 0.5f
                : projection == VideoMode.P180 || projection == VideoMode.FISHEYE ? 0.7f : 1f;
        float w = (right - left) * keep, h = (bottom - top) * keep;
        float cx = (left + right) / 2, cy = (top + bottom) / 2;
        if (w / h > aspect) w = h * aspect;
        else h = w / aspect;
        return new Rect((int) (cx - w / 2), (int) (cy - h / 2), (int) (cx + w / 2), (int) (cy + h / 2));
    }

    private void drawStatusBar(Canvas canvas, Level level) {
        final float baseline = H - STATUS_H / 2 + 9;
        String left;
        if (level.loading) {
            left = "Loading…";
        } else {
            int folders = 0, videos = 0;
            for (Entry e : level.items) {
                if (e.kind == Entry.Kind.VIDEO) videos++;
                else folders++;
            }
            left = stack.size() == 1
                    ? level.items.size() + (level.items.size() == 1 ? " server" : " servers")
                    : String.format(Locale.ROOT, "%d items  (%d folders, %d videos)", level.items.size(), folders, videos);
            if (!level.query.isEmpty()) left = level.shown.size() + " of " + left + " match the search";
        }
        drawText(canvas, left, 36, baseline, W * 0.6f, statusPaint);
        final String notice = rootNotice;
        if (stack.size() == 1 && !level.loading && notice != null) {
            final float x = 36 + statusPaint.measureText(left) + 40;
            drawIcon(canvas, "dialog-warning", new RectF(x, H - STATUS_H / 2 - 18, x + 36, H - STATUS_H / 2 + 18), bitmapPaint);
            drawText(canvas, notice, x + 50, baseline, W * 0.6f - x, statusPaint);
        }
        final String hint = "Tap: open    Slide on touchpad / drag scrollbar: scroll    Back: up";
        canvas.drawText(hint, W - 36 - statusPaint.measureText(hint), baseline, statusPaint);
    }

    // Icons --------------------------------------------------------------------------------------

    /** Largest rect of the given width/height ratio, scaled by {@code scale}, centered in {@code outer}. */
    private static RectF insetToAspect(RectF outer, float scale, float aspect) {
        float h = outer.height() * scale, w = h * aspect;
        if (w > outer.width() * scale) {
            w = outer.width() * scale;
            h = w / aspect;
        }
        return new RectF(outer.centerX() - w / 2, outer.centerY() - h / 2, outer.centerX() + w / 2, outer.centerY() + h / 2);
    }

    // Playback overlay ---------------------------------------------------------------------------

    /** Panes over the playback overlay: messages, the seek indicator, the resume offer, the volume slider. */
    private void addOverlayPanes(List<Layer> panes) {
        final MainActivity.PlayerStatus status = status();
        final int state = status != null ? status.state : MainActivity.STATE_OPENING;
        String message = null;
        if (playError != null) message = playError;
        else if (opening || state == MainActivity.STATE_OPENING) message = "Opening " + playingTitle + "…";
        else if (status != null && status.reconnecting) message = "Connection lost. Reconnecting…";
        else if (SystemClock.uptimeMillis() < noticeUntil) message = notice;
        else if (recenterAt > 0) message = recenterMessage();
        final String shown = message;
        if (shown != null) panes.add(c -> drawMessage(c, shown));
        if (SystemClock.uptimeMillis() < seekOsdUntil + (overlay ? 0 : PANEL_FADE_MS)) panes.add(c -> drawSeekOsd(c, status));
        if (overlay && resumeOffered()) panes.add(this::drawResumeOffer);
        if (slider != SLIDER_NONE && overlay) panes.add(this::drawSlider);
    }

    /** The control bar (while shown or fading out). */
    private void drawOverlay(Canvas canvas) {
        final MainActivity.PlayerStatus status = status();
        if (!overlay && SystemClock.uptimeMillis() >= overlayFadeUntil) return;

        drawGlass(canvas, BAR, 64, WINDOW);
        final CharSequence title = TextUtils.ellipsize(playingTitle, centeredTitlePaint, BAR.width() - 80, TextUtils.TruncateAt.END);
        canvas.drawText(title, 0, title.length(), BAR.centerX(), TITLE_BASELINE, centeredTitlePaint);

        // Seek bar along the bottom: elapsed time on the left, total on the right.
        final double position = status != null ? status.position : 0;
        final double duration = status != null ? status.duration : 0;
        canvas.drawText(formatTime(position), BAR.left + 40, TIME_BASELINE, statusPaint);
        if (duration > 0) {
            final String total = formatTime(duration);
            canvas.drawText(total, BAR.right - 40 - statusPaint.measureText(total), TIME_BASELINE, statusPaint);
        }
        fill.setColor(Color.argb(55, 255, 255, 255));
        canvas.drawRoundRect(SEEK, 13, 13, fill);
        if (duration > 0) {
            final float progress = (float) Math.max(0, Math.min(1, position / duration));
            fill.setColor(ACCENT);
            canvas.drawRoundRect(SEEK.left, SEEK.top, SEEK.left + SEEK.width() * progress, SEEK.bottom, 13, 13, fill);
            if (hover == HOVER_SEEK) {
                fill.setColor(TEXT);
                canvas.drawRoundRect(pointerX - 3, SEEK.top - 10, pointerX + 3, SEEK.bottom + 10, 3, 3, fill);
                final String target = formatTime(duration * (pointerX - SEEK.left) / SEEK.width());
                canvas.drawText(target, pointerX - statusPaint.measureText(target) / 2, SEEK.top - 16, statusPaint);
            }
        }

        for (int i = 0; i < BUTTON_COUNT; i++) {
            if (isLifted(i)) drawLiftShadow(canvas, BUTTONS[i], BUTTONS[i].height() / 2);
            else drawBarButton(canvas, i, status, false);
        }
        drawInfoPane(canvas);
    }

    private static boolean isRoundButton(int index) {
        return index == BUTTON_LIBRARY || index == BUTTON_RECENTER || index == BUTTON_STOP;
    }

    /** One bar button; `raised` draws the hovered look on a solid background for the lift surface. */
    private void drawBarButton(Canvas canvas, int i, MainActivity.PlayerStatus status, boolean raised) {
        final RectF rect = BUTTONS[i];
        final boolean enabled = buttonEnabled(i);
        final boolean hovered = (raised || i == hover) && enabled;
        final boolean round = isRoundButton(i);
        final float corner = rect.height() / 2;  // pills and circles
        if (round) drawGlass(canvas, rect, corner, raised ? RAISED : WINDOW);
        if (raised) fill.setColor(round ? HOVER_FILL : RAISED);
        else fill.setColor(hovered ? HOVER_FILL : round ? Color.TRANSPARENT : BUTTON);
        canvas.drawRoundRect(rect, corner, corner, fill);
        // Icon and label centered together; icon-only buttons get a larger icon.
        final String label = buttonLabel(i);
        final float iconSize = label.isEmpty() ? Math.min(60, rect.height() - 16) : 48, gap = label.isEmpty() ? 0 : 14;
        final float width = iconSize + gap + buttonPaint.measureText(label);
        final float left = rect.centerX() - width / 2;
        drawIcon(canvas, buttonIcon(i, status), new RectF(left, rect.centerY() - iconSize / 2, left + iconSize,
                rect.centerY() + iconSize / 2), enabled ? bitmapPaint : dimmedPaint);
        canvas.drawText(label, left + iconSize + gap, rect.centerY() + 11, buttonPaint);
    }

    private void drawResumeOffer(Canvas canvas) {
        drawGlass(canvas, RESUME_BOX, 48, MENU);
        final String question = "Continue from " + formatTime(resumeAt) + "?";
        canvas.drawText(question, RESUME_BOX.centerX() - messagePaint.measureText(question) / 2, RESUME_BOX.top + 100, messagePaint);
        final String[] labels = {"Resume", "Start over"};
        final RectF[] buttons = {RESUME_BUTTON, RESTART_BUTTON};
        final int[] targets = {HOVER_RESUME, HOVER_RESTART};
        for (int i = 0; i < 2; i++) {
            final RectF button = buttons[i];
            fill.setColor(hover == targets[i] ? HOVER_FILL : i == 0 ? Color.argb(70, 255, 255, 255) : BUTTON);
            canvas.drawRoundRect(button, button.height() / 2, button.height() / 2, fill);
            canvas.drawText(labels[i], button.centerX() - buttonPaint.measureText(labels[i]) / 2, button.centerY() + 11, buttonPaint);
        }
    }

    /** Swipe-seek indicator: a glass disc with the direction and amount, and the new position. */
    private void drawSeekOsd(Canvas canvas, MainActivity.PlayerStatus status) {
        final float cx = W / 2f, cy = H / 2f - 40, r = SEEK_OSD_RADIUS;
        drawGlass(canvas, new RectF(cx - r, cy - r, cx + r, cy + r), r, MENU);
        final float icon = 96;
        drawIcon(canvas, seekOsdTotal < 0 ? "media-seek-backward" : "media-seek-forward",
                new RectF(cx - icon / 2, cy - 74, cx + icon / 2, cy - 74 + icon), bitmapPaint);
        final String amount = (seekOsdTotal < 0 ? "−" : "+") + Math.abs(seekOsdTotal) + "s";
        canvas.drawText(amount, cx - keyPaint.measureText(amount) / 2, cy + 70, keyPaint);
        if (status != null) {
            String time = formatTime(status.position);
            if (status.duration > 0) time += " / " + formatTime(status.duration);
            final float width = statusPaint.measureText(time) + 48;
            final RectF pill = new RectF(cx - width / 2, cy + r + 18, cx + width / 2, cy + r + 72);
            drawGlass(canvas, pill, pill.height() / 2, MENU);
            canvas.drawText(time, pill.left + 24, pill.centerY() + 9, statusPaint);
        }
    }

    private void drawSlider(Canvas canvas) {
        final RectF popup = sliderPopup(slider), track = sliderTrack(slider), button = sliderButton(slider);
        drawGlass(canvas, popup, popup.width() / 2, MENU);

        final float value = sliderFraction();
        final boolean active = hover == HOVER_SLIDER || draggingSlider;
        final float knobY = track.bottom - track.height() * value;
        fill.setColor(Color.argb(55, 255, 255, 255));
        canvas.drawRoundRect(track, 11, 11, fill);
        fill.setColor(ACCENT);
        if (slider == SLIDER_VOLUME) {
            canvas.drawRoundRect(track.left, knobY, track.right, track.bottom, 11, 11, fill);
        } else {
            // Tilt fills from level (the middle) toward the knob, with a mark at level.
            final float middle = track.centerY();
            canvas.drawRoundRect(track.left, Math.min(middle, knobY), track.right, Math.max(middle, knobY), 11, 11, fill);
            canvas.drawRect(track.left - 10, middle - 2, track.right + 10, middle + 2, fill);
            final String label = tilt == 0 ? "0°" : (tilt > 0 ? "+" : "−") + Math.abs(tilt) + "°";
            canvas.drawText(label, popup.centerX() - buttonPaint.measureText(label) / 2, popup.top + 56, buttonPaint);
        }
        fill.setColor(active ? ACCENT : TEXT);
        canvas.drawCircle(track.centerX(), knobY, active ? 24 : 20, fill);

        if (hover == HOVER_SLIDER_BUTTON) {
            fill.setColor(HOVER_FILL);
            canvas.drawCircle(button.centerX(), button.centerY(), button.height() / 2, fill);
        }
        if (slider == SLIDER_VOLUME) {
            final float size = 56;
            drawIcon(canvas, value <= 0 ? "audio-volume-muted" : "audio-volume-high",
                    new RectF(button.centerX() - size / 2, button.centerY() - size / 2,
                            button.centerX() + size / 2, button.centerY() + size / 2), bitmapPaint);
        } else {
            final String level = "Level";
            canvas.drawText(level, button.centerX() - statusPaint.measureText(level) / 2, button.centerY() + 9, statusPaint);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Subtitles: drawn onto their own surface, which native code places under the video.

    void setSubtitleSurface(Surface surface) {
        subtitleSurface = surface;
    }

    // Must match kSubtitlePixelsWide/High in renderer.h.
    private static final int SUBTITLE_W = 2048, SUBTITLE_H = 320;

    private Canvas lockSubtitleCanvas() {
        if (subtitleSurface == null) return null;
        try {
            final Canvas canvas = subtitleSurface.lockHardwareCanvas();
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            return canvas;
        } catch (Exception e) {
            Log.e(TAG, "Subtitle canvas unavailable", e);
            return null;
        }
    }

    void showSubtitle(String text) {
        final Canvas canvas = lockSubtitleCanvas();
        if (canvas == null) return;
        if (!text.isEmpty()) {
            final StaticLayout layout = layout(text, subtitlePaint, SUBTITLE_W - 160, 3, Layout.Alignment.ALIGN_CENTER);
            final float top = SUBTITLE_H - layout.getHeight() - 16;
            float lineLeft = SUBTITLE_W, lineRight = 0;
            for (int i = 0; i < layout.getLineCount(); i++) {
                lineLeft = Math.min(lineLeft, layout.getLineLeft(i));
                lineRight = Math.max(lineRight, layout.getLineRight(i));
            }
            fill.setColor(Color.argb(160, 0, 0, 0));
            canvas.drawRoundRect(80 + lineLeft - 30, top - 12, 80 + lineRight + 30, SUBTITLE_H - 6, 28, 28, fill);
            canvas.save();
            canvas.translate(80, top);
            layout.draw(canvas);
            canvas.restore();
        }
        subtitleSurface.unlockCanvasAndPost(canvas);
    }

    /**
     * A picture subtitle (PGS, VobSub): drawn as large, relative to the screen, as it was authored
     * for the video frame (the subtitle strip spans 90% of the screen width), within the strip.
     */
    void showSubtitleImage(int[] pixels, int width, int height, int canvasWidth) {
        final Canvas canvas = lockSubtitleCanvas();
        if (canvas == null) return;
        final Bitmap bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
        float scale = canvasWidth > 0 ? SUBTITLE_W / 0.9f / canvasWidth : 1;
        scale = Math.min(scale, Math.min((SUBTITLE_W - 40f) / width, (SUBTITLE_H - 12f) / height));
        final float w = width * scale, h = height * scale;
        canvas.drawBitmap(bitmap, null, new RectF((SUBTITLE_W - w) / 2, SUBTITLE_H - 6 - h, (SUBTITLE_W + w) / 2, SUBTITLE_H - 6),
                bitmapPaint);
        subtitleSurface.unlockCanvasAndPost(canvas);
    }

    private void drawPopup(Canvas canvas) {
        final RectF frame = popup.frame();
        drawGlass(canvas, frame, 36, MENU);
        for (int i = 0; i < popup.labels.length; i++) {
            final RectF row = popup.row(i);
            if (hover == TARGET_POPUP + i) {
                fill.setColor(HOVER_FILL);
                canvas.drawRoundRect(row, 28, 28, fill);
            }
            float x = row.left + 20;
            if (i == popup.selected) {
                drawIcon(canvas, "checkmark", new RectF(x, row.centerY() - 20, x + 40, row.centerY() + 20), bitmapPaint);
            }
            x += 56;
            if (popup.icons != null) {
                drawIcon(canvas, popup.icons[i], new RectF(x, row.centerY() - 22, x + 44, row.centerY() + 22), bitmapPaint);
                x += 64;
            }
            drawText(canvas, popup.labels[i], x, row.centerY() + 11, row.right - x - 16, buttonPaint);
        }
    }

    // Helpers ------------------------------------------------------------------------------------

    private static StaticLayout layout(String text, TextPaint paint, int width, int maxLines, Layout.Alignment alignment) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, Math.max(1, width))
                .setAlignment(alignment)
                .setMaxLines(maxLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    private static void drawText(Canvas canvas, String text, float x, float baseline, float maxWidth, TextPaint paint) {
        final CharSequence shown = TextUtils.ellipsize(text, paint, maxWidth, TextUtils.TruncateAt.END);
        canvas.drawText(shown, 0, shown.length(), x, baseline, paint);
    }

    /** Like drawText, but keeps the end of a long text visible (where the user is typing). */
    private static void drawTextEnd(Canvas canvas, String text, float x, float baseline, float maxWidth, TextPaint paint) {
        final CharSequence shown = TextUtils.ellipsize(text, paint, maxWidth, TextUtils.TruncateAt.START);
        canvas.drawText(shown, 0, shown.length(), x, baseline, paint);
    }

    private static TextPaint textPaint(float size, int color) {
        final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(size);
        paint.setColor(color);
        return paint;
    }

    private static String formatTime(double seconds) {
        final long s = (long) Math.max(0, seconds);
        return s >= 3600
                ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private static String describe(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
