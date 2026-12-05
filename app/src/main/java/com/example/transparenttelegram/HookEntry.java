package com.example.transparenttelegram;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import dalvik.system.DexFile;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Transparent Telegram v5 -- универсальная версия (без привязки к именам R8).
 *
 * Что нового по сравнению с v4 (проверено разбором dex беты 12.10.6):
 *
 *  A. Цвета через провайдер ресурсов.
 *     В бете почти все цвета UI берутся через static-метод Theme (i6.v0) с сигнатурой (int, ResourceProvider).
 *     Если провайдер не null (а в чате он всегда не null), метод вызывает provider.G0(key)
 *     и НЕ заходит в корневой getColor(boolean[], int, boolean). Поэтому в чате хук на корневой метод
 *     не срабатывал: стеклянные панели (шапка, закреп) оставались тёмными и почти непрозрачными.
 *     Теперь хукается и этот вариант: static int-метод Theme с параметрами (int, <interface>).
 *
 *  B. Фон чата.
 *     Обои чата рисует вложенный View внутри SizeNotifierFrameLayout (в 12.10.6 -- cw0),
 *     и только пока флаг skipBackgroundDrawing == false (проверено по байткоду: при true onDraw
 *     пропускает весь блок отрисовки обоев). Класс ищется структурно: View-класс с методом
 *     setSkipBackgroundDrawing(boolean) (имя метода R8 не переименовывает). На нём: аргумент
 *     принудительно true, плюс true ставится при onAttachedToWindow.
 *
 *  C. Прозрачность панелей отдельно.
 *     Для ключей из PANEL_NAMES альфа принудительно опускается до PANEL_ALPHA
 *     (чем меньше, тем прозрачнее). Крутите константу под вкус.
 *
 *  D. (v19) Заливка стеклянных панелей.
 *     Разбор dex AyuGram 20261005: BlurredBackgroundDrawableRenderNode.updateDisplayList() рисует
 *     заливку панели через Canvas.drawColor(backgroundColor) в RecordingCanvas самой панели, причём
 *     backgroundColor = Theme.multAlpha(Theme.getColor(key, provider), 0.76..0.85), то есть почти
 *     непрозрачный, и рисуется дважды. Общий потолок GLASS_DRAWCOLOR_CAP=0x30 на двух слоях всё
 *     равно давал ~34% чёрного поверх фона окна -- шапка получалась темнее списка. Теперь drawColor
 *     на "маленьком" канвасе (высота <= GLASS_PANEL_MAX_HEIGHT_FRACTION от высоты экрана) режется до
 *     GLASS_FILL_ALPHA (0x00 -- заливки нет вообще), а на больших канвасах остаётся прежний потолок.
 *
 *  E. (v22) Поиск классов НЕ зависит от пакетов.
 *     Разбор dex оригинального Telegram 13.4.3 и беты 13.4.4 показал: R8 с repackageclasses
 *     выкладывает почти все классы приложения (15+ тысяч) в ДЕФОЛТНЫЙ пакет, а org.telegram.ui.ActionBar.*
 *     и org.telegram.ui.Components.* там пусты. В AyuGram пакеты сохранены -- поэтому там всё работало.
 *     В 13.4.x (проверено по dex):
 *       - Theme (896 static int-полей) -- класс в дефолтном пакете (hhb в 13.4.3, wtb в 13.4.4);
 *         внутри все три точки входа на месте: w0(boolean[],int,boolean), v0(int,<interface>), p1(F,I)I;
 *       - карта "ключ -> имя" -- static ()SparseArray в отдельном маленьком классе (2 поля, 4 метода,
 *         в classes3.dex), а не в Theme;
 *       - SizeNotifierFrameLayout -- дефолтный пакет (fga / psa), extends FrameLayout, с
 *         setSkipBackgroundDrawing(Z) и drawBlurRect(Canvas,F,Rect,Paint,Z[,I]).
 *     Из-за пустых пакетов Theme не находился, getColor-хуки не ставились, цвета "windowBackgroundWhite"
 *     и т.п. оставались непрозрачными (на них нет альфы), а обои чата не отключались -- отсюда белая пелена.
 *     Теперь поиск двухступенчатый: сначала быстрый путь по старым пакетам (AyuGram -- поведение
 *     не изменилось), и только если ничего не найдено -- полный структурный проход по всем классам
 *     приложения (дефолтный пакет + org.telegram.*, без TL-классов), результат кэшируется.
 *
 *  F. (v23) Убираем "таблетки" стекла у верхних панелей чата (кнопка назад, имя, звонок/меню, закреп).
 *     По скриншотам: в оригинальном Telegram они рисовались чёрными непрозрачными, в бете -- прозрачными,
 *     но с кривой кромкой (rim/обводка шейдера стекла). В AyuGram таких таблеток нет вообще, текст лежит
 *     прямо на обоях. Разбор dex 13.4.3/13.4.4: таблетку рисует Drawable-фон (в 13.4.4 -- ll25 с
 *     RenderNode-эффектом k25 и шейдером background_color_premultiplied/shader_offset; плюс fm0 с
 *     va6 -- foreground_color_premultiplied), то есть класс Drawable, имена R8-обфусцированы. Поэтому
 *     класс не ищется по имени: при первом вызове RuntimeShader.setFloatUniform по стеку берутся
 *     классы-Drawable (потомки android.graphics.drawable.Drawable), и у них глушится draw(Canvas),
 *     но только если хост-View лежит в верхней части окна (PILL_TOP_FRACTION). Нижняя панель ввода,
 *     вкладки и всё остальное не трогаются. Работает только для оригинального Telegram и беты
 *     (пакеты org.telegram.messenger*): AyuGram "идеальный", его поведение не меняется.
 *
 *  G. (v24) По dex беты 13.4.4: таблетки рисуют Drawable-классы, наследники одного базового Drawable
 *     (hm0 -- стеклянная таблетка с кромкой, ll25 -- блюр-фон), причём ll25 вызывается напрямую из
 *     View.onDraw (v22, p12), без setBackground, то есть Drawable.getCallback() == null и хост-View
 *     по callback не определить. Поэтому дополнительно выученные View-классы (те, что есть в стеке
 *     шейдера) оборачиваются: во время их onDraw/dispatchDraw/draw в ThreadLocal лежит текущая View,
 *     и положение таблетки определяется по ней.
 *
 *  H. (v25) По логу v24: Drawable-таблетка (fc0/fg0) рисуется из контейнера X.V0() внутри dispatchDraw, а её
 *     callback -- полноэкранный контейнер (y=0, h=2369), поэтому "центр хоста" всегда посередине экрана
 *     и правило "верхняя часть" не срабатывало. Bounds таблетки лежат в координатах хоста, поэтому
 *     положение считается как y хоста в окне + центр bounds Drawable (для обычного фона-View bounds
 *     локальные, и результат тот же, что и раньше).
 *
 * Остальное как в v4: Theme = класс с максимумом static int-полей,
 * карта "ключ -> имя" -- static SparseArray-метод без аргументов со строкой "windowBackgroundWhite".
 *
 * Что сломает модуль: переименование LaunchActivity, изменение строк ключей темы или имени
 * setSkipBackgroundDrawing. Всё это видно в логе Xposed по префиксу [TT].
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final Set<String> TARGET_PACKAGES = new HashSet<>(Arrays.asList(
            "org.telegram.messenger",
            "org.telegram.messenger.beta",
            "org.telegram.messenger.web",
            "com.radolyn.ayugram",
            "com.radolyn.ayugram.web",
            "tw.nekomimi.nekogram",
            "nekox.messenger"
    ));

    private static final String LAUNCH_ACTIVITY_CLASS = "org.telegram.ui.LaunchActivity";
    private static final String ACTIONBAR_PKG = "org.telegram.ui.ActionBar.";
    private static final String COMPONENTS_PKG = "org.telegram.ui.Components.";
    private static final String SIZE_NOTIFIER_NAME = "org.telegram.ui.Components.SizeNotifierFrameLayout";
    private static final String SKIP_BG_METHOD = "setSkipBackgroundDrawing";

    /**
     * Версия сборки -- меняйте при каждой правке констант/логики ниже, чтобы в логе Xposed
     * сразу было видно, какая именно сборка тестируется, без сверки с файлом вручную.
     * Формат свободный, главное -- чтобы отличалось от предыдущего значения.
     */
    private static final String MODULE_VERSION = "v25 (2026-12-04: положение таблетки = позиция хост-View + центр bounds Drawable, потому что по логу v24 хост -- полноэкранный контейнер, а таблетки лежат в его координатах; v24: таблетки, которые рисует View.onDraw без callback, определяются через \"текущую рисуемую View\"; v23: глушатся Drawable-таблетки стекла у верхних панелей чата "
            + "в оригинале и бете -- класс определяется по стеку вызова RuntimeShader, без имён R8; "
            + "AyuGram не затрагивается; v22: поиск Theme/карты ключей/SizeNotifier без привязки к пакетам)";

    /**
     * Диагностический рубильник для нативного SIGSEGV-краша AyuGram (com.exteragram.messenger
     * .plugins.PluginsController.applyBlacklist, детерминированный адрес сбоя во всех попытках).
     * Краш происходит УЖЕ ПОСЛЕ того, как handleLoadPackage отрабатывает полностью без
     * исключений -- то есть не в нашей Java-логике напрямую, а где-то в рантайм-состоянии
     * ART/хуков, с которым потом сталкивается код самого AyuGram. На бете и стабильной (те же
     * хуки, тот же лог) краша нет -- значит, дело в чём-то, что пересекается именно со
     * структурой классов AyuGram. false здесь отключает самые новые и самые "системные" хуки
     * (RuntimeShader/RenderNode/BaseRecordingCanvas из hookGlass()/hookRenderEffectKillSwitch())
     * -- именно они трогают низкоуровневые графические классы платформы, а не только классы
     * самого Telegram. Если после этого AyuGram перестанет падать -- причина локализована
     * именно в них, и дальше можно включать по одному хуку, чтобы найти виновника точнее.
     * Если упадёт всё равно -- дело не в HookEntry.java вообще (стоит проверить без TeleVip
     * и/или сообщить баг самим разработчикам AyuGram, раз крашится их PluginsController).
     */
    private static final boolean ENABLE_EARLY_FRAMEWORK_HOOKS = true;

    /**
     * Общее затемнение: чёрный с этой альфой кладётся на окно и все "залитые" фоны.
     * Было 0x80 (50%) -- отсюда общая темнота. 0x00 = без затемнения, 0xFF = сплошной чёрный.
     */
    private static final int ALPHA = 0x60;
    private static final int WINDOW_BACKGROUND_COLOR = Color.argb(ALPHA, 0, 0, 0);
    private static final int BLUR_ALPHA = 0x40;
    private static final int TEXT_COLOR_LIGHT = Color.argb(0xFF, 0xEE, 0xEE, 0xEE);

    /**
     * Максимальная альфа для "панельных" ключей (закреп, верхние панели чата).
     * 0x00 -- полностью прозрачно, 0xFF -- как было. Если баннер всё ещё тёмный, уменьшайте.
     */
    private static final int PANEL_ALPHA = 0x10;

    /** Минимум static int-полей у класса Theme (в реальности ~850-900). */
    private static final int THEME_MIN_STATIC_INTS = 200;

    /** Имена ключей темы (строки, R8 их не трогает). */
    private static final String[] BG_NAMES = {
            "windowBackgroundWhite",
            "windowBackgroundGray",
            "windowBackgroundUnchecked",
            "chat_wallpaper",
    };
    private static final String[] TEXT_NAMES = {
            "windowBackgroundWhiteBlackText",
            "windowBackgroundWhiteGrayText",
            "actionBarDefaultTitle",
            "actionBarDefaultIcon",
    };
    /**
     * Панели: альфа ограничивается сверху PANEL_ALPHA, цвет сохраняется.
     * Если шапка чата (кнопки назад/звонок/заголовок) всё ещё тёмная, добавьте сюда
     * "glass_targetMainTopPanel" -- но он же влияет на верхнюю панель списка чатов.
     */
    private static final String[] PANEL_NAMES = {
            "chat_topPanelBackground",
            "actionBarDefault",
            "actionBarDefaultArchived",
            "glass_targetMainTopPanel",
    };
    private static final String KEY_MARKER = "windowBackgroundWhite";

    /**
     * (v22) Предел размера "карты ключей" при полном проходе: у holder-класса в 13.4.x всего
     * 2 поля и 4 метода. Берём с запасом, чтобы не дёргать рефлексией и не вызывать случайные
     * static-методы у тысяч больших классов.
     */
    private static final int KEY_MAP_HOLDER_MAX_FIELDS = 8;
    private static final int KEY_MAP_HOLDER_MAX_METHODS = 12;

    /**
     * (v23) true -- убирать Drawable-"таблетки" стекла у верхних панелей чата в оригинале и бете.
     * false -- оставить как в v22 (в бете будет кривая обводка, в оригинале чёрные таблетки).
     */
    private static final boolean REMOVE_TOP_GLASS_PILLS = true;
    /** Хост-View, чей центр выше этой доли высоты окна, считается верхней панелью (шапка, закреп). */
    private static final float PILL_TOP_FRACTION = 0.25f;
    /** Сколько вызовов RuntimeShader разбирать по стеку, чтобы найти классы Drawable-таблеток. */
    private static final int PILL_LEARN_STACK_BUDGET = 400;
    /** Включается только для оригинала/беты (не для AyuGram и других форков). */
    private static volatile boolean pillRemovalEnabled = false;
    private static final AtomicInteger pillLearnBudget = new AtomicInteger(PILL_LEARN_STACK_BUDGET);
    private static final AtomicInteger pillDiagLogCount = new AtomicInteger(0);
    private static final Set<Class<?>> pillDrawableClasses =
            Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());
    private static final Set<Method> pillDrawMethodsHooked = new HashSet<>();
    private static final Object PILL_HOOK_LOCK = new Object();
    private static volatile WeakReference<View> lastRootRef = null;
    /** (v24) View, которая сейчас выполняет onDraw/dispatchDraw/draw (только выученные классы). */
    private static final ThreadLocal<View> currentDrawView = new ThreadLocal<>();
    private static final Set<Class<?>> pillViewClasses =
            Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());
    private static final Set<Method> pillViewMethodsHooked = new HashSet<>();

    private static volatile List<Class<?>> uiClasses = null;
    /** (v22) Кэш полного списка классов приложения; строится только если быстрый путь ничего не нашёл. */
    private static volatile List<Class<?>> allAppClassesCache = null;
    private static final Object ALL_CLASSES_LOCK = new Object();
    private static volatile ClassLoader appClassLoader = null;

    private static volatile Set<Integer> backgroundKeys = null;
    private static volatile Set<Integer> textKeys = null;
    private static volatile Set<Integer> panelKeys = null;
    private static volatile Map<Integer, String> keyNamesByValue = null;
    private static final Object KEYS_LOCK = new Object();
    private static volatile boolean keysResolveFailed = false;
    private static volatile boolean resolving = false;

    private static final AtomicInteger getColorPatchLogCount = new AtomicInteger(0);

    // =====================================================================
    // Структурный поиск
    // =====================================================================

    /**
     * Перечисляет имена классов из всех dex загрузчика (БЕЗ загрузки классов).
     * filterPrefix == null -- "классы приложения": дефолтный пакет (имя без точки, R8-repackage)
     * и org.telegram.*, кроме TL-слоя (org.telegram.tgnet.*) -- там тысячи классов-схем в
     * необфусцированных сборках, и среди них нет ни Theme, ни View.
     */
    private static List<String> listClassNames(ClassLoader cl, String filterPrefix) {
        List<String> out = new ArrayList<>();
        try {
            Object pathList = XposedHelpers.getObjectField(cl, "pathList");
            Object[] elements = (Object[]) XposedHelpers.getObjectField(pathList, "dexElements");
            for (Object element : elements) {
                Object df = XposedHelpers.getObjectField(element, "dexFile");
                if (df == null) continue;
                Enumeration<String> en = ((DexFile) df).entries();
                while (en.hasMoreElements()) {
                    String name = en.nextElement();
                    if (name.indexOf('$') >= 0) continue;
                    if (filterPrefix != null) {
                        if (!name.startsWith(filterPrefix)) continue;
                    } else {
                        boolean defaultPkg = name.indexOf('.') < 0;
                        boolean tg = name.startsWith("org.telegram.") && !name.startsWith("org.telegram.tgnet.");
                        if (!defaultPkg && !tg) continue;
                    }
                    out.add(name);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] listClassNames(" + filterPrefix + ") failed: " + t);
        }
        return out;
    }

    /** Верхнеуровневые классы (без вложенных), БЕЗ запуска <clinit>. */
    private static List<Class<?>> loadClasses(ClassLoader cl, List<String> names) {
        List<Class<?>> out = new ArrayList<>(names.size());
        for (String name : names) {
            try {
                // initialize=false: не форсируем <clinit>, иначе Theme упадёт раньше времени
                out.add(Class.forName(name, false, cl));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** Классы пакета (быстрый путь: для AyuGram и других сборок без repackage). */
    private static List<Class<?>> listClasses(ClassLoader cl, String prefix) {
        return loadClasses(cl, listClassNames(cl, prefix));
    }

    /**
     * (v22) Все классы приложения без привязки к пакетам. Дорого (15+ тысяч имён в 13.4.x),
     * поэтому вызывается только как запасной путь и кэшируется.
     */
    private static List<Class<?>> listAllAppClasses(ClassLoader cl) {
        List<Class<?>> cached = allAppClassesCache;
        if (cached != null) return cached;
        synchronized (ALL_CLASSES_LOCK) {
            if (allAppClassesCache != null) return allAppClassesCache;
            long t0 = System.currentTimeMillis();
            List<String> names = listClassNames(cl, null);
            List<Class<?>> classes = loadClasses(cl, names);
            XposedBridge.log("[TT] полный проход по классам приложения: имён=" + names.size()
                    + ", загружено=" + classes.size() + ", " + (System.currentTimeMillis() - t0) + " мс");
            allAppClassesCache = classes;
            return classes;
        }
    }

    private static Class<?> findThemeClass(List<Class<?>> classes) {
        Class<?> best = null;
        int bestCount = 0;
        for (Class<?> c : classes) {
            int cnt = 0;
            try {
                if (c.isInterface()) continue;
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType() == int.class && Modifier.isStatic(f.getModifiers())) cnt++;
                }
            } catch (Throwable ignored) {
                continue;
            }
            if (cnt > bestCount) {
                bestCount = cnt;
                best = c;
            }
        }
        if (best != null && bestCount >= THEME_MIN_STATIC_INTS) {
            XposedBridge.log("[TT] Theme class = " + best.getName() + " (static ints: " + bestCount + ")");
            return best;
        }
        XposedBridge.log("[TT] Theme class не найден (max static ints = " + bestCount + ", классов: "
                + classes.size() + ")");
        return null;
    }

    /** Индекс первого int-параметра или -1. */
    private static int firstIntIndex(Class<?>[] p) {
        for (int i = 0; i < p.length; i++) if (p[i] == int.class) return i;
        return -1;
    }

    private static boolean onlyColorParamTypes(Class<?>[] p) {
        for (Class<?> t : p) {
            if (t != int.class && t != boolean.class && t != boolean[].class) return false;
        }
        return true;
    }

    /**
     * Все точки входа getColor:
     *  - корневой: static int-метод с boolean[] и одним int (в 12.10.6 -- w0, в 13.4.x тоже w0);
     *  - вариант с провайдером ресурсов: static int-метод (int, <interface>) (в 12.10.6 -- v0);
     *    именно им пользуются чат и стеклянные панели;
     *  - запасной вариант, если корневого нет: static (I)I.
     */
    private static List<Method> findGetColorMethods(Class<?> themeClass) {
        List<Method> primary = new ArrayList<>();
        List<Method> providerVariants = new ArrayList<>();
        List<Method> fallback = new ArrayList<>();
        Method[] methods;
        try {
            methods = themeClass.getDeclaredMethods();
        } catch (Throwable t) {
            XposedBridge.log("[TT] getDeclaredMethods(Theme) failed: " + t);
            return primary;
        }
        for (Method m : methods) {
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != int.class) continue;
            Class<?>[] p = m.getParameterTypes();

            // (int key, ResourceProvider provider)
            if (p.length == 2 && p[0] == int.class && !p[1].isPrimitive() && p[1].isInterface()) {
                providerVariants.add(m);
                continue;
            }

            if (p.length == 0 || p.length > 3 || !onlyColorParamTypes(p)) continue;

            int ints = 0;
            boolean hasBoolArray = false;
            for (Class<?> t : p) {
                if (t == int.class) ints++;
                if (t == boolean[].class) hasBoolArray = true;
            }
            if (ints != 1) continue;

            if (hasBoolArray) primary.add(m);
            else if (p.length == 1) fallback.add(m);
        }
        List<Method> result = new ArrayList<>(primary.isEmpty() ? fallback : primary);
        result.addAll(providerVariants);
        return result;
    }

    /**
     * Ищет static no-arg метод -> SparseArray с "windowBackgroundWhite" и возвращает имя->ключ.
     * strict == true -- полный проход по всем классам приложения: пропускаем всё, что не похоже на
     * маленький holder (мало полей/методов), чтобы не вызывать случайные static-методы.
     */
    private static Map<String, Integer> findNameToKeyMap(List<Class<?>> classes, boolean strict) {
        for (Class<?> c : classes) {
            Method[] ms;
            try {
                if (c.isInterface()) continue;
                if (strict) {
                    if (c.getDeclaredFields().length > KEY_MAP_HOLDER_MAX_FIELDS) continue;
                }
                ms = c.getDeclaredMethods();
                if (strict && ms.length > KEY_MAP_HOLDER_MAX_METHODS) continue;
            } catch (Throwable t) {
                continue;
            }
            for (Method m : ms) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != SparseArray.class) continue;
                try {
                    m.setAccessible(true);
                    Object res = m.invoke(null);
                    Map<String, Integer> map = invert(res);
                    if (map != null && map.containsKey(KEY_MARKER)) {
                        XposedBridge.log("[TT] карта ключей: " + c.getName() + "." + m.getName()
                                + "() -> " + map.size() + " записей");
                        return map;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> invert(Object res) {
        if (!(res instanceof SparseArray)) return null;
        SparseArray<Object> sa = (SparseArray<Object>) res;
        Map<String, Integer> out = new HashMap<>();
        for (int i = 0; i < sa.size(); i++) {
            Object v = sa.valueAt(i);
            if (v instanceof String) out.put((String) v, sa.keyAt(i));
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * Ленивое разрешение ключей. Только изнутри сработавшего хука getColor:
     * к этому моменту Theme уже инициализирован.
     */
    private static void resolveKeys() {
        if (backgroundKeys != null || keysResolveFailed || resolving) return;
        synchronized (KEYS_LOCK) {
            if (backgroundKeys != null || keysResolveFailed || resolving) return;
            resolving = true;
            try {
                List<Class<?>> classes = uiClasses;
                if (classes == null) {
                    keysResolveFailed = true;
                    return;
                }
                // 1. Быстрый путь: уже собранный список (пакет ActionBar или, если он пуст, все классы).
                Map<String, Integer> nameToKey = findNameToKeyMap(classes, false);

                // 2. (v22) Запасной путь: карта в отдельном holder-классе вне пакета ActionBar.
                if (nameToKey == null) {
                    ClassLoader cl = appClassLoader;
                    if (cl != null) {
                        nameToKey = findNameToKeyMap(listAllAppClasses(cl), true);
                    }
                }
                if (nameToKey == null) {
                    keysResolveFailed = true;
                    XposedBridge.log("[TT] карта ключей не найдена -- getColor-хук не будет патчить цвета. "
                            + "View/Canvas-хуки работают как обычно.");
                    return;
                }

                Set<Integer> bg = new HashSet<>();
                Set<Integer> txt = new HashSet<>();
                Set<Integer> pnl = new HashSet<>();
                Map<Integer, String> names = new HashMap<>();

                for (String n : BG_NAMES) {
                    Integer k = nameToKey.get(n);
                    if (k != null) {
                        bg.add(k);
                        names.put(k, n);
                    }
                }
                for (String n : TEXT_NAMES) {
                    Integer k = nameToKey.get(n);
                    if (k != null) {
                        txt.add(k);
                        names.put(k, n);
                    }
                }
                for (String n : PANEL_NAMES) {
                    Integer k = nameToKey.get(n);
                    if (k != null && !bg.contains(k)) {
                        pnl.add(k);
                        names.put(k, n);
                    }
                }
                if (bg.isEmpty() && txt.isEmpty() && pnl.isEmpty()) {
                    keysResolveFailed = true;
                    XposedBridge.log("[TT] нужные имена ключей не найдены в карте");
                    return;
                }
                keyNamesByValue = names;
                textKeys = txt;
                panelKeys = pnl;
                backgroundKeys = bg; // последним: по нему проверяется готовность
                XposedBridge.log("[TT] ключи разрешены: bg=" + bg.size() + ", text=" + txt.size()
                        + ", panel=" + pnl.size());
            } finally {
                resolving = false;
            }
        }
    }

    private static boolean isDarkColor(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        int luminance = (r * 299 + g * 587 + b * 114) / 1000;
        return luminance < 110;
    }

    // =====================================================================
    // Фон чата: SizeNotifierFrameLayout.setSkipBackgroundDrawing
    // =====================================================================

    private static final WeakHashMap<Object, Boolean> SKIP_APPLIED = new WeakHashMap<>();

    private static Class<?> findSkipBackgroundClass(ClassLoader cl) {
        // 1. Необфусцированное имя (стабильные сборки без R8, форки).
        Class<?> direct = XposedHelpers.findClassIfExists(SIZE_NOTIFIER_NAME, cl);
        if (direct != null && hasSkipMethod(direct)) return direct;

        // 2. Структурно, быстрый путь: класс-View в org.telegram.ui.Components с методом
        //    setSkipBackgroundDrawing(boolean) (AyuGram и сборки с сохранёнными пакетами).
        for (Class<?> k : listClasses(cl, COMPONENTS_PKG)) {
            try {
                if (!View.class.isAssignableFrom(k)) continue;
                if (hasSkipMethod(k)) return k;
            } catch (Throwable ignored) {
            }
        }

        // 3. (v22) Структурно, без привязки к пакету: в 13.4.x SizeNotifierFrameLayout лежит в
        //    дефолтном пакете (fga/psa) и extends FrameLayout. Сначала дешёвая проверка
        //    наследования, и только у FrameLayout-потомков -- поиск метода.
        for (Class<?> k : listAllAppClasses(cl)) {
            try {
                if (!FrameLayout.class.isAssignableFrom(k)) continue;
                if (hasSkipMethod(k)) return k;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean hasSkipMethod(Class<?> k) {
        try {
            k.getDeclaredMethod(SKIP_BG_METHOD, boolean.class);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void hookChatBackground(ClassLoader cl) {
        try {
            final Class<?> sn = findSkipBackgroundClass(cl);
            if (sn == null) {
                XposedBridge.log("[TT] класс с " + SKIP_BG_METHOD + " не найден -- обои чата не отключены");
                return;
            }
            XposedBridge.log("[TT] SizeNotifier class = " + sn.getName());

            // Всегда true: ChatActivity сам вызывает setSkipBackgroundDrawing(false) после анимаций.
            XposedHelpers.findAndHookMethod(sn, SKIP_BG_METHOD, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.args[0] = Boolean.TRUE;
                }
            });

            // Один раз на экземпляр: включаем пропуск отрисовки обоев.
            XposedHelpers.findAndHookMethod(sn, "onAttachedToWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        synchronized (SKIP_APPLIED) {
                            if (SKIP_APPLIED.containsKey(self)) return;
                            SKIP_APPLIED.put(self, Boolean.TRUE);
                        }
                        XposedHelpers.callMethod(self, SKIP_BG_METHOD, Boolean.TRUE);
                    } catch (Throwable t) {
                        XposedBridge.log("[TT] skip background failed: " + t);
                    }
                }
            });
            XposedBridge.log("[TT] chat background hooks installed");
        } catch (Throwable t) {
            XposedBridge.log("[TT] hookChatBackground failed: " + t);
        }
    }

    /**
     * Ищет static int-метод Theme с сигнатурой (float, int) или (int, float) -- в 12.10.6
     * это i6.l1(F,I)I, в 13.4.x -- p1(F,I)I: alpha-blend хелпер, множит альфу цвета на
     * float-коэффициент.
     * Стеклянные панели считают итоговый цвет тонировки через
     * dh.b.d(): i6.v0(key, provider) -> i6.l1(intensity, color) -> кэшируется в поле.
     * Первый шаг (v0) уже патчится через hookColorMethod, но если intensity > 1 или
     * если panel-ключ не попал в PANEL_NAMES, результат может остаться тёмным --
     * поэтому альфа результата l1 дополнительно ограничивается тут же, без знания ключа.
     */
    private static Method findAlphaBlendMethod(Class<?> themeClass) {
        try {
            for (Method m : themeClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != int.class) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length != 2) continue;
                if ((p[0] == float.class && p[1] == int.class) || (p[0] == int.class && p[1] == float.class)) {
                    return m;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] findAlphaBlendMethod failed: " + t);
        }
        return null;
    }

    private void hookAlphaBlendMethod(final Method method) {
        final String label = method.getDeclaringClass().getName() + "." + method.getName();
        try {
            method.setAccessible(true);
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object resultObj = param.getResult();
                        if (!(resultObj instanceof Integer)) return;
                        int original = (Integer) resultObj;
                        int a = Color.alpha(original);
                        if (a > GLASS_BLEND_ALPHA_CAP && isDarkColor(original)) {
                            int patched = (original & 0x00FFFFFF) | (GLASS_BLEND_ALPHA_CAP << 24);
                            param.setResult(patched);
                            if (glassLogCount.incrementAndGet() <= 20) {
                                XposedBridge.log("[TT] BLEND " + label + ": "
                                        + Integer.toHexString(original) + " -> " + Integer.toHexString(patched));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("[TT] hooked alpha-blend " + label);
        } catch (Throwable t) {
            XposedBridge.log("[TT] hook alpha-blend " + label + " failed: " + t);
        }
    }

    // =====================================================================
    // Стеклянные панели (liquid glass): шапки, закреп, пузыри в чате
    // =====================================================================

    /** Во сколько раз ослабить цвет-тонировку стекла (1.0 = как было, 0.0 = без тонировки). */
    private static final float GLASS_TINT_SCALE = 0.35f;
    /** Потолок альфы для полупрозрачных тёмных drawColor на БОЛЬШИХ канвасах (затемнения и т.п.). */
    private static final int GLASS_DRAWCOLOR_CAP = 0x30;
    /** false -- не трогать полупрозрачные drawColor (если что-то лишнее стало прозрачным). */
    private static final boolean GLASS_PATCH_DRAWCOLOR = true;

    /**
     * (v19) Потолок альфы заливки именно СТЕКЛЯННЫХ панелей -- drawColor на маленьком канвасе
     * (см. GLASS_PANEL_MAX_HEIGHT_FRACTION). 0x00 = заливки нет вовсе, шапка полностью
     * "сквозная", как список. Если без заливки читаемость плохая -- поставьте 0x08..0x14.
     */
    private static final int GLASS_FILL_ALPHA = 0x00;

    /**
     * (v19) Канвас считается канвасом стеклянной панели, если его высота не больше этой доли
     * высоты экрана. Шапка списка/чата, закреп, нижняя панель вкладок, поле ввода -- все заметно
     * ниже 22% экрана; полноэкранные View и затемнения диалогов -- выше.
     */
    private static final float GLASS_PANEL_MAX_HEIGHT_FRACTION = 0.22f;

    /**
     * (v20) По логам v19: у RecordingCanvas крупных стеклянных панелей (в т.ч. шапки) getHeight()
     * и clipBounds равны 0 -- размер канваса неизвестен, и правило по высоте их не ловит
     * ("drawColor panel=false canvasH=0 clipH=0 c22e4056 -> 302e4056"). Заливка стекла при этом
     * всегда имеет alpha ~0xC2 (multAlpha(цвет, 0.76) в BlurredBackgroundColorProviderThemed).
     * Поэтому если размер неизвестен, то тёмный drawColor с alpha в диапазоне
     * [GLASS_FILL_MIN_ALPHA, 0xFE] тоже считается заливкой стекла. Обычный фон страницы
     * (60000000, alpha 0x60) в этот диапазон не попадает и остаётся с потолком 0x30.
     */
    private static final int GLASS_FILL_MIN_ALPHA = 0x80;

    /** Высота экрана в px; заполняется из первой Activity. 0 -- ещё неизвестна (тогда правило не применяется). */
    private static volatile int screenHeightPx = 0;
    private static final AtomicInteger drawColorLogCount = new AtomicInteger(0);

    /**
     * У BLEND-хука (Theme.l1) отдельный, более низкий потолок альфы, чем у PANEL_ALPHA.
     * Причина видна в байткоде: ch.e.A() рисует d.e (результат l1) через Canvas.drawColor
     * ДВАЖДЫ подряд в один RecordingCanvas (до и после отрисовки вложенного RenderNode).
     * Два одинаковых полупрозрачных слоя друг на друге складываются не линейно, а по формуле
     * альфа-композитинга: итоговая_альфа = 1 - (1 - a)^2. Например a=0x28/255≈16% дают на
     * выходе ≈29%, а поверх фона окна (тоже ~38% альфа) это уже больше половины непрозрачности --
     * визуально "почти не видно обоев", хотя в логе каждое отдельное значение выглядит прозрачным.
     * Поэтому здесь нужно заметно меньшее число, чем для панелей, которые рисуются один раз.
     */
    /**
     * Потолок альфы для ОБЩЕГО хука на Theme.changeBrightness (используется по всему
     * приложению для десятков целей, не только для стекла -- например, для фона карточек-
     * групп в настройках). Раньше здесь стоял 0x00 (полная невидимость), из-за чего
     * настройки в AyuGram выглядели неравномерно серыми -- теперь берём тот же умеренный
     * потолок, что и у панелей (PANEL_ALPHA), чтобы такие элементы становились полупрозрачными
     * наравне с остальным интерфейсом, а не то невидимыми, то полностью непрозрачными.
     * Полное обнуление тонировки именно стекла шапки делает отдельный точечный хук
     * neutralizeLiquidGlassTint -- он не затрагивает карточки настроек.
     */
    private static final int GLASS_BLEND_ALPHA_CAP = 0x10;

    private static final AtomicInteger glassLogCount = new AtomicInteger(0);
    private static final AtomicInteger shaderDiagLogCount = new AtomicInteger(0);

    /**
     * (v19) true, если канвас -- RecordingCanvas стеклянной панели (маленький по высоте).
     * Берём меньшее из getHeight() и высоты clipBounds: на RecordingCanvas getHeight() --
     * размер RenderNode, а clip может быть уже, если панель пишется в больший узел.
     */
    private static boolean isGlassPanelCanvas(Canvas canvas, int[] outHeights) {
        try {
            int screenH = screenHeightPx;
            int h = canvas.getHeight();
            int ch = h;
            try {
                Rect r = canvas.getClipBounds();
                if (r != null && !r.isEmpty()) ch = r.height();
            } catch (Throwable ignored) {
            }
            if (outHeights != null) {
                outHeights[0] = h;
                outHeights[1] = ch;
            }
            if (screenH <= 0) return false;
            int eff = Math.min(h > 0 ? h : Integer.MAX_VALUE, ch > 0 ? ch : Integer.MAX_VALUE);
            if (eff == Integer.MAX_VALUE) return false;
            return eff <= screenH * GLASS_PANEL_MAX_HEIGHT_FRACTION;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Наш собственный вызов setStatusBarColor(TRANSPARENT) в prepareWindow/applyTransparency --
     * одноразовый, а Telegram сам перевызывает setStatusBarColor() с цветом из темы
     * (actionBarDefault) при каждом обновлении темы/layout, что перетирает наш прозрачный
     * цвет. Поэтому вместо одноразового вызова хукаем сам метод: чем бы его ни вызвали,
     * подменяем аргумент на прозрачный.
     *
     * android.view.Window.setStatusBarColor/setNavigationBarColor -- АБСТРАКТНЫЕ методы
     * (у самого Window нет тела, Xposed не может их хукнуть: "is abstract: it has no body
     * to hook"). Реальная реализация лежит в конкретном рантайм-подклассе окна (обычно
     * com.android.internal.policy.PhoneWindow). Поэтому хукаем не Window.class, а
     * window.getClass() у уже живого объекта окна -- по одному разу на класс.
     */
    private static final Set<Class<?>> statusBarHookedClasses = new HashSet<>();
    private static final Object STATUS_BAR_HOOK_LOCK = new Object();

    private static void hookStatusBarColor(Window window) {
        if (window == null) return;
        Class<?> wc = window.getClass();
        synchronized (STATUS_BAR_HOOK_LOCK) {
            if (!statusBarHookedClasses.add(wc)) return;
        }
        try {
            boolean ok1 = hookFirstConcreteOverride(wc, "setStatusBarColor");
            boolean ok2 = hookFirstConcreteOverride(wc, "setNavigationBarColor");
            if (ok1 || ok2) {
                XposedBridge.log("[TT] " + wc.getName() + " setStatusBarColor/setNavigationBarColor hook installed");
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] hookStatusBarColor failed for " + wc.getName() + ": " + t);
        }
    }

    /**
     * Ищем сами, вручную поднимаясь по иерархии от window.getClass(), первый класс, который
     * РЕАЛЬНО объявляет (getDeclaredMethod, не getMethod) неабстрактную версию метода, и
     * хукаем его напрямую через XposedBridge.hookMethod. XposedHelpers.findAndHookMethod
     * иногда резолвит не тот класс (разово ловили ту же "is abstract" ошибку даже после
     * перехода на window.getClass() -- похоже, getMethod в редких случаях возвращает
     * Method, формально объявленный на абстрактном Window, если конкретный подкласс метод
     * не переопределяет напрямую). Ручной обход устойчивее.
     */
    private static boolean hookFirstConcreteOverride(Class<?> start, String methodName) {
        Class<?> c = start;
        while (c != null && c != Object.class) {
            try {
                Method m = c.getDeclaredMethod(methodName, int.class);
                if (!Modifier.isAbstract(m.getModifiers())) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.args[0] = Color.TRANSPARENT;
                        }
                    });
                    return true;
                }
            } catch (NoSuchMethodException ignored) {
                // этот класс метод не объявляет -- идём выше
            } catch (Throwable t) {
                XposedBridge.log("[TT] hookFirstConcreteOverride(" + methodName + ") failed on "
                        + c.getName() + ": " + t);
            }
            c = c.getSuperclass();
        }
        return false;
    }

    private static void hookGlass() {
        // 1. Шейдер стекла принимает цвет тонировки как uniform "foreground_color_premultiplied"
        //    (premultiplied RGBA). Домножение всех четырёх компонент = ослабление альфы тонировки.
        try {
            Class<?> rs = XposedHelpers.findClassIfExists("android.graphics.RuntimeShader", null);
            if (rs != null) {
                XposedHelpers.findAndHookMethod(rs, "setFloatUniform", String.class,
                        float.class, float.class, float.class, float.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                learnGlassDrawable();
                                try {
                                    if (shaderDiagLogCount.incrementAndGet() <= 15) {
                                        XposedBridge.log("[TT][DIAG] RuntimeShader.setFloatUniform(4f) name="
                                                + param.args[0] + " v=" + param.args[1] + "," + param.args[2]
                                                + "," + param.args[3] + "," + param.args[4]);
                                    }
                                    if (!"foreground_color_premultiplied".equals(param.args[0])) return;
                                    for (int i = 1; i <= 4; i++) {
                                        param.args[i] = ((Float) param.args[i]) * GLASS_TINT_SCALE;
                                    }
                                    if (glassLogCount.incrementAndGet() <= 5) {
                                        XposedBridge.log("[TT] glass tint scaled x" + GLASS_TINT_SCALE);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                XposedBridge.log("[TT] RuntimeShader hook installed");

                // Диагностика: перехватываем ВСЕ перегрузки setFloatUniform/setColorUniform,
                // на случай если реальный вызов идёт не через (String,F,F,F,F), как показал
                // разбор байткода, а через другую сигнатуру (например float[] или setColorUniform).
                try {
                    for (Method m : rs.getDeclaredMethods()) {
                        String mn = m.getName();
                        if (!mn.equals("setFloatUniform") && !mn.equals("setColorUniform")) continue;
                        Class<?>[] pt = m.getParameterTypes();
                        // 4-float overload уже хукнута отдельно выше -- не дублируем.
                        if (pt.length == 5 && pt[1] == float.class) continue;
                        m.setAccessible(true);
                        final String label = mn + Arrays.toString(pt);
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                learnGlassDrawable();
                                try {
                                    if (shaderDiagLogCount.incrementAndGet() <= 25) {
                                        StringBuilder sb = new StringBuilder("[TT][DIAG] RuntimeShader.")
                                                .append(label).append(" args=");
                                        for (Object a : param.args) sb.append(a).append(' ');
                                        XposedBridge.log(sb.toString());
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                    }
                } catch (Throwable t) {
                    XposedBridge.log("[TT] RuntimeShader diag hooks failed: " + t);
                }
            } else {
                XposedBridge.log("[TT] RuntimeShader не найден (Android < 13?)");
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] RuntimeShader hook failed: " + t);
        }

        // 2. Заливка стекла рисуется Canvas.drawColor на RenderNode-канвасе. Он RecordingCanvas,
        //    а RecordingCanvas переопределяет drawColor, поэтому хука на Canvas.drawColor мало.
        //    (v19) На маленьком канвасе (стеклянная панель) заливка режется до GLASS_FILL_ALPHA,
        //    на больших -- прежний потолок GLASS_DRAWCOLOR_CAP.
        try {
            Class<?> brc = XposedHelpers.findClassIfExists("android.graphics.BaseRecordingCanvas", null);
            if (brc != null) {
                XposedHelpers.findAndHookMethod(brc, "drawColor", int.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            int c = (Integer) param.args[0];
                            int a = Color.alpha(c);
                            if (!isDarkColor(c)) return;

                            int[] heights = new int[2];
                            boolean bySize = false;
                            if (param.thisObject instanceof Canvas) {
                                bySize = isGlassPanelCanvas((Canvas) param.thisObject, heights);
                            }
                            // (v20) размер канваса неизвестен (RecordingCanvas отдаёт 0) --
                            // опознаём заливку стекла по цвету: тёмный, alpha 0x80..0xFE.
                            boolean byAlpha = !bySize && heights[0] <= 0
                                    && a >= GLASS_FILL_MIN_ALPHA && a < 255;
                            boolean panel = bySize || byAlpha;

                            int cap;
                            if (panel) {
                                cap = GLASS_FILL_ALPHA;
                            } else if (a == 255) {
                                param.args[0] = WINDOW_BACKGROUND_COLOR;
                                return;
                            } else if (GLASS_PATCH_DRAWCOLOR) {
                                cap = GLASS_DRAWCOLOR_CAP;
                            } else {
                                return;
                            }

                            if (a > cap) {
                                int patched = (c & 0x00FFFFFF) | (cap << 24);
                                param.args[0] = patched;
                                if (drawColorLogCount.incrementAndGet() <= 40) {
                                    XposedBridge.log("[TT] drawColor panel=" + panel
                                            + (bySize ? "(size)" : byAlpha ? "(alpha)" : "")
                                            + " canvasH=" + heights[0] + " clipH=" + heights[1]
                                            + " screenH=" + screenHeightPx + " "
                                            + Integer.toHexString(c) + " -> " + Integer.toHexString(patched));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
                XposedBridge.log("[TT] BaseRecordingCanvas.drawColor hook installed");
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] BaseRecordingCanvas hook failed: " + t);
        }
    }

    // =====================================================================
    // (v23) Таблетки стекла у верхних панелей: поиск Drawable по стеку шейдера
    // =====================================================================

    private static boolean isIgnoredFrame(String cn) {
        return cn.startsWith("android.") || cn.startsWith("java.") || cn.startsWith("javax.")
                || cn.startsWith("dalvik.") || cn.startsWith("libcore.") || cn.startsWith("com.android.")
                || cn.startsWith("androidx.") || cn.startsWith("kotlin.") || cn.startsWith("de.robv.")
                || cn.startsWith("org.lsposed.") || cn.startsWith("LSPHooker") || cn.startsWith("J.")
                || cn.startsWith("com.example.transparenttelegram.");
    }

    /**
     * Вызывается из хуков RuntimeShader.setFloatUniform/setColorUniform. Шейдер стекла настраивается
     * внутри отрисовки Drawable-фона панели, поэтому в стеке есть класс-потомок Drawable. Его имя
     * не важно (R8): берём класс по самому стеку и глушим у него draw(Canvas) для верхних панелей.
     */
    private static void learnGlassDrawable() {
        if (!REMOVE_TOP_GLASS_PILLS || !pillRemovalEnabled) return;
        if (pillLearnBudget.decrementAndGet() < 0) return;
        try {
            ClassLoader cl = appClassLoader;
            if (cl == null) return;
            StackTraceElement[] st = new Throwable().getStackTrace();
            boolean logIt = pillDiagLogCount.incrementAndGet() <= 6;
            StringBuilder sb = logIt ? new StringBuilder("[TT][DIAG] shader stack:") : null;
            int shown = 0;
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (isIgnoredFrame(cn)) continue;
                if (sb != null && shown++ < 10) sb.append(' ').append(cn).append('.').append(e.getMethodName());
                Class<?> k;
                try {
                    k = Class.forName(cn, false, cl);
                } catch (Throwable t) {
                    continue;
                }
                if (Drawable.class.isAssignableFrom(k) && !pillDrawableClasses.contains(k)) {
                    hookPillDrawable(k);
                } else if (View.class.isAssignableFrom(k)) {
                    hookPillViewDraw(k, e.getMethodName());
                }
            }
            if (sb != null) XposedBridge.log(sb.toString());
        } catch (Throwable t) {
            XposedBridge.log("[TT] learnGlassDrawable failed: " + t);
        }
    }

    private static void hookPillDrawable(Class<?> k) {
        Class<?> c = k;
        Method draw = null;
        while (c != null && c != Drawable.class && c != Object.class) {
            try {
                Method m = c.getDeclaredMethod("draw", Canvas.class);
                if (!Modifier.isAbstract(m.getModifiers())) {
                    draw = m;
                    break;
                }
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                break;
            }
            c = c.getSuperclass();
        }
        pillDrawableClasses.add(k);
        if (draw == null) {
            XposedBridge.log("[TT] pill drawable " + k.getName() + ": draw(Canvas) не найден");
            return;
        }
        synchronized (PILL_HOOK_LOCK) {
            if (!pillDrawMethodsHooked.add(draw)) {
                scheduleInvalidatePillHosts();
                return;
            }
        }
        try {
            draw.setAccessible(true);
            XposedBridge.hookMethod(draw, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        if (!(self instanceof Drawable)) return;
                        // Метод мог быть найден в суперклассе -- глушим только выученные классы.
                        if (!pillDrawableClasses.contains(self.getClass())) return;
                        if (isTopPillHost((Drawable) self)) {
                            param.setResult(null);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("[TT] pill drawable hooked: " + draw.getDeclaringClass().getName()
                    + ".draw (learned from " + k.getName() + ")");
            scheduleInvalidatePillHosts();
        } catch (Throwable t) {
            XposedBridge.log("[TT] hookPillDrawable failed for " + k.getName() + ": " + t);
        }
    }

    private static final AtomicInteger pillHostLogCount = new AtomicInteger(0);

    /**
     * (v24) Класс View из стека шейдера: оборачиваем её onDraw/dispatchDraw/draw, чтобы знать, какая View
     * сейчас рисует Drawable без callback. Сама отрисовка не меняется.
     */
    private static void hookPillViewDraw(Class<?> k, String frameMethod) {
        if (!"onDraw".equals(frameMethod) && !"dispatchDraw".equals(frameMethod) && !"draw".equals(frameMethod)) {
            return;
        }
        Method m;
        try {
            m = k.getDeclaredMethod(frameMethod, Canvas.class);
        } catch (Throwable t) {
            return;
        }
        if (Modifier.isAbstract(m.getModifiers())) return;
        pillViewClasses.add(k);
        synchronized (PILL_HOOK_LOCK) {
            if (!pillViewMethodsHooked.add(m)) {
                scheduleInvalidatePillHosts();
                return;
            }
        }
        try {
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        param.setObjectExtra("tt_prev_view", currentDrawView.get());
                        if (param.thisObject instanceof View) currentDrawView.set((View) param.thisObject);
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object prev = param.getObjectExtra("tt_prev_view");
                        currentDrawView.set(prev instanceof View ? (View) prev : null);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("[TT] pill view draw hooked: " + m.getDeclaringClass().getName() + "."
                    + m.getName() + " (learned from " + k.getName() + ")");
            scheduleInvalidatePillHosts();
        } catch (Throwable t) {
            XposedBridge.log("[TT] hookPillViewDraw failed for " + k.getName() + ": " + t);
        }
    }

    /** Хост-View Drawable: по цепочке callback, а если там не View -- текущая рисуемая выученная View. */
    private static View resolvePillHost(Drawable d) {
        Drawable.Callback cb = d.getCallback();
        int guard = 0;
        while (cb instanceof Drawable && guard++ < 6) {
            cb = ((Drawable) cb).getCallback();
        }
        if (cb instanceof View) return (View) cb;
        return currentDrawView.get();
    }

    private static final Set<String> pillHostLogKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * true, если таблетка лежит в верхней части окна. Положение = y хоста в окне + центр bounds Drawable:
     * у фона-View bounds локальные (центр = середина View), у таблеток внутри полноэкранного контейнера
     * bounds заданы в координатах контейнера.
     */
    private static boolean isTopPillHost(Drawable d) {
        int screenH = screenHeightPx;
        if (screenH <= 0) return false;
        View v = resolvePillHost(d);
        Rect b = d.getBounds();
        if (v == null) {
            if (pillHostLogCount.incrementAndGet() <= 12) {
                Drawable.Callback cb = d.getCallback();
                XposedBridge.log("[TT][DIAG] pill drawable " + d.getClass().getName()
                        + " без хост-View (callback=" + (cb == null ? "null" : cb.getClass().getName())
                        + "), bounds=" + b.toShortString());
            }
            return false;
        }
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        float centerY = (b != null && !b.isEmpty()) ? loc[1] + b.centerY() : loc[1] + v.getHeight() / 2f;
        boolean top = centerY < screenH * PILL_TOP_FRACTION;
        String key = v.getClass().getName() + "|" + d.getClass().getName() + "|" + (int) (centerY / 60f)
                + "|" + top;
        if (pillHostLogKeys.size() < 40 && pillHostLogKeys.add(key)) {
            XposedBridge.log("[TT][DIAG] pill host " + v.getClass().getName() + " hostY=" + loc[1]
                    + " hostH=" + v.getHeight() + " bounds=" + (b != null ? b.toShortString() : "null")
                    + " centerY=" + (int) centerY + " drawable=" + d.getClass().getName()
                    + " -> " + (top ? "skip" : "keep"));
        }
        return top;
    }

    /** После обучения перерисовываем View с выученными фонами, иначе таблетка остаётся до первой инвалидации. */
    private static void scheduleInvalidatePillHosts() {
        try {
            WeakReference<View> ref = lastRootRef;
            final View root = ref != null ? ref.get() : null;
            if (root == null) return;
            root.post(new Runnable() {
                @Override
                public void run() {
                    invalidatePillHosts(root, 0);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void invalidatePillHosts(View v, int depth) {
        if (v == null || depth > 40) return;
        try {
            Drawable bg = v.getBackground();
            if ((bg != null && pillDrawableClasses.contains(bg.getClass()))
                    || pillViewClasses.contains(v.getClass())) {
                v.invalidate();
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) invalidatePillHosts(g.getChildAt(i), depth + 1);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Крайняя мера, если BLEND/PANEL-хуков всё равно не хватит: полностью отключить
     * RenderEffect стекла (блюр + тонировка целиком) на уровне RenderNode.setRenderEffect.
     * Стекло станет плоским, без блюра, но зато гарантированно не тёмным -- этот путь
     * ничего не знает про ключи тем и не может промахнуться мимо них.
     * По умолчанию выключено, чтобы не терять блюр без необходимости.
     */
    private static final boolean DISABLE_GLASS_RENDER_EFFECT = true;

    private static void hookRenderEffectKillSwitch() {
        if (!DISABLE_GLASS_RENDER_EFFECT) return;
        try {
            Class<?> rn = XposedHelpers.findClassIfExists("android.graphics.RenderNode", null);
            Class<?> re = XposedHelpers.findClassIfExists("android.graphics.RenderEffect", null);
            if (rn == null || re == null) return;
            XposedHelpers.findAndHookMethod(rn, "setRenderEffect", re, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.args[0] = null;
                }
            });
            XposedBridge.log("[TT] RenderNode.setRenderEffect kill-switch installed");
        } catch (Throwable t) {
            XposedBridge.log("[TT] RenderNode.setRenderEffect kill-switch failed: " + t);
        }
    }

    // =====================================================================
    // Точка входа
    // =====================================================================

    /**
     * Печатает версию сборки и текущие значения всех подстраиваемых констант в лог Xposed
     * при каждой загрузке пакета. Смотрите строку "[TT] ==== Transparent Telegram ..." в
     * начале лога, чтобы сразу понять, какая именно сборка и с какими цифрами тестируется.
     */
    private static void logVersionBanner(String packageName) {
        XposedBridge.log("[TT] ==== Transparent Telegram " + MODULE_VERSION + " ====");
        XposedBridge.log("[TT] Loading: " + packageName);
        XposedBridge.log("[TT] ALPHA(общий фон)=0x" + Integer.toHexString(ALPHA)
                + " PANEL_ALPHA(панели)=0x" + Integer.toHexString(PANEL_ALPHA)
                + " GLASS_BLEND_ALPHA_CAP(changeBrightness)=0x" + Integer.toHexString(GLASS_BLEND_ALPHA_CAP)
                + " GLASS_DRAWCOLOR_CAP=0x" + Integer.toHexString(GLASS_DRAWCOLOR_CAP)
                + " GLASS_FILL_ALPHA=0x" + Integer.toHexString(GLASS_FILL_ALPHA)
                + " PANEL_MAX_H=" + GLASS_PANEL_MAX_HEIGHT_FRACTION
                + " GLASS_FILL_MIN_ALPHA=0x" + Integer.toHexString(GLASS_FILL_MIN_ALPHA)
                + " NEUTRALIZE_BLUR_RECT_BARS=" + NEUTRALIZE_BLUR_RECT_BARS
                + " BLUR_ALPHA=0x" + Integer.toHexString(BLUR_ALPHA));
        XposedBridge.log("[TT] DISABLE_GLASS_RENDER_EFFECT=" + DISABLE_GLASS_RENDER_EFFECT
                + " DEBUG_LOG_TOP_VIEWS=" + DEBUG_LOG_TOP_VIEWS
                + " GLASS_PATCH_DRAWCOLOR=" + GLASS_PATCH_DRAWCOLOR
                + " ENABLE_EARLY_FRAMEWORK_HOOKS=" + ENABLE_EARLY_FRAMEWORK_HOOKS
                + " MAX_SOURCE_SCAN_ATTEMPTS=" + MAX_SOURCE_SCAN_ATTEMPTS
                + " REMOVE_TOP_GLASS_PILLS=" + REMOVE_TOP_GLASS_PILLS
                + " pillRemovalEnabled=" + pillRemovalEnabled
                + " PILL_TOP_FRACTION=" + PILL_TOP_FRACTION);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGES.contains(lpparam.packageName)) {
            return;
        }

        final String packageName = lpparam.packageName;
        final ClassLoader cl = lpparam.classLoader;
        appClassLoader = cl;
        pillRemovalEnabled = REMOVE_TOP_GLASS_PILLS && packageName.startsWith("org.telegram.messenger");
        logVersionBanner(packageName);

        // ---------- 1. LaunchActivity: окно ----------
        try {
            Class<?> launchActivityClass = XposedHelpers.findClass(LAUNCH_ACTIVITY_CLASS, cl);

            XposedHelpers.findAndHookMethod(launchActivityClass, "onCreate", Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                prepareWindow((Activity) param.thisObject);
                            } catch (Throwable t) {
                                XposedBridge.log("[TT] before onCreate failed: " + t);
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                applyTransparency((Activity) param.thisObject);
                            } catch (Throwable t) {
                                XposedBridge.log("[TT] after onCreate failed: " + t);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(launchActivityClass, "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                applyTransparency((Activity) param.thisObject);
                            } catch (Throwable t) {
                                XposedBridge.log("[TT] onResume failed: " + t);
                            }
                        }
                    });

            XposedBridge.log("[TT] LaunchActivity hooks installed for " + packageName);
        } catch (Throwable t) {
            XposedBridge.log("[TT] LaunchActivity hook failed for " + packageName + ": " + t);
        }

        // ---------- 2. Theme.getColor: структурный поиск ----------
        try {
            // Быстрый путь: пакет ActionBar (AyuGram и сборки без repackage).
            List<Class<?>> classes = listClasses(cl, ACTIONBAR_PKG);
            XposedBridge.log("[TT] классов в " + ACTIONBAR_PKG + ": " + classes.size());
            Class<?> themeClass = classes.isEmpty() ? null : findThemeClass(classes);

            // (v22) Запасной путь: R8 repackage -- классы Theme/holder лежат в дефолтном пакете.
            if (themeClass == null) {
                XposedBridge.log("[TT] Theme не найден в " + ACTIONBAR_PKG + " -- полный проход по классам приложения");
                classes = listAllAppClasses(cl);
                themeClass = findThemeClass(classes);
            }
            uiClasses = classes;

            if (themeClass != null) {
                List<Method> getColors = findGetColorMethods(themeClass);
                if (getColors.isEmpty()) {
                    XposedBridge.log("[TT] getColor-методы в Theme не найдены");
                }
                for (Method m : getColors) {
                    hookColorMethod(m, firstIntIndex(m.getParameterTypes()));
                }

                // Общий Theme.changeBrightness -- теперь с умеренным потолком (см. комментарий
                // у GLASS_BLEND_ALPHA_CAP), а не с обнулением в ноль. Полное обнуление именно
                // тонировки стекла шапки делает отдельный точечный хук neutralizeLiquidGlassTint
                // (вызывается из обхода дерева View, бьёт только по объекту стекла).
                Method blend = findAlphaBlendMethod(themeClass);
                if (blend != null) {
                    hookAlphaBlendMethod(blend);
                } else {
                    XposedBridge.log("[TT] alpha-blend метод (F,I)I в Theme не найден");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] структурный поиск Theme упал: " + t);
        }

        // ---------- 2b. Фон чата ----------
        hookChatBackground(cl);

        // ---------- 2c. Стекло (шапки/закреп) ----------
        if (ENABLE_EARLY_FRAMEWORK_HOOKS) {
            hookGlass();
            hookRenderEffectKillSwitch();
        } else {
            XposedBridge.log("[TT] ENABLE_EARLY_FRAMEWORK_HOOKS=false -- RuntimeShader/RenderNode/"
                    + "BaseRecordingCanvas хуки пропущены (диагностика нативного краша AyuGram)");
        }

        // ---------- 3. View.setBackgroundColor / setBackground ----------
        try {
            XposedHelpers.findAndHookMethod(View.class, "setBackgroundColor", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                int color = (Integer) param.args[0];
                                if (Color.alpha(color) == 255) {
                                    param.args[0] = (color & 0x00FFFFFF) | (ALPHA << 24);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(View.class, "setBackground", Drawable.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Drawable d = (Drawable) param.args[0];
                                if (d == null) return;

                                if (d instanceof ColorDrawable) {
                                    int c = ((ColorDrawable) d).getColor();
                                    if (Color.alpha(c) == 255) {
                                        param.args[0] = new ColorDrawable((c & 0x00FFFFFF) | (ALPHA << 24));
                                    }
                                    return;
                                }

                                if (d.getOpacity() == PixelFormat.OPAQUE) {
                                    d.mutate().setAlpha(ALPHA);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });

            XposedBridge.log("[TT] View background hooks installed for " + packageName);
        } catch (Throwable t) {
            XposedBridge.log("[TT] View background hooks failed for " + packageName + ": " + t);
        }

        // ---------- 4. Canvas.drawColor / drawRect ----------
        try {
            XposedHelpers.findAndHookMethod(Canvas.class, "drawColor", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                int c = (Integer) param.args[0];
                                if (Color.alpha(c) == 255 && isDarkColor(c)) {
                                    param.args[0] = WINDOW_BACKGROUND_COLOR;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(Canvas.class, "drawRect",
                    float.class, float.class, float.class, float.class, Paint.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Paint paint = (Paint) param.args[4];
                                if (paint == null) return;
                                int c = paint.getColor();
                                if (Color.alpha(c) == 255 && isDarkColor(c)) {
                                    paint.setColor(WINDOW_BACKGROUND_COLOR);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(Canvas.class, "drawRect",
                    RectF.class, Paint.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Paint paint = (Paint) param.args[1];
                                if (paint == null) return;
                                int c = paint.getColor();
                                if (Color.alpha(c) == 255 && isDarkColor(c)) {
                                    paint.setColor(WINDOW_BACKGROUND_COLOR);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });

            XposedBridge.log("[TT] Canvas hooks installed for " + packageName);
        } catch (Throwable t) {
            XposedBridge.log("[TT] Canvas hooks failed for " + packageName + ": " + t);
        }
    }

    /** Хук одного варианта getColor. keyArgIndex -- индекс int-ключа в параметрах. */
    private void hookColorMethod(final Method method, final int keyArgIndex) {
        if (keyArgIndex < 0) return;
        final String label = method.getDeclaringClass().getName() + "." + method.getName();
        try {
            method.setAccessible(true);
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        resolveKeys();
                        Set<Integer> bg = backgroundKeys;
                        Set<Integer> txt = textKeys;
                        Set<Integer> pnl = panelKeys;
                        if (bg == null && txt == null && pnl == null) return;

                        int key = (Integer) param.args[keyArgIndex];
                        Object resultObj = param.getResult();
                        if (!(resultObj instanceof Integer)) return;
                        int original = (Integer) resultObj;

                        if (bg != null && bg.contains(key)) {
                            if (Color.alpha(original) == 255) {
                                param.setResult(WINDOW_BACKGROUND_COLOR);
                                if (getColorPatchLogCount.incrementAndGet() <= 60) {
                                    Map<Integer, String> names = keyNamesByValue;
                                    XposedBridge.log("[TT] BG " + label + "("
                                            + (names != null ? names.get(key) : key) + "): "
                                            + Integer.toHexString(original) + " -> "
                                            + Integer.toHexString(WINDOW_BACKGROUND_COLOR));
                                }
                            }
                            return;
                        }

                        if (pnl != null && pnl.contains(key)) {
                            if (Color.alpha(original) > PANEL_ALPHA) {
                                int patched = (original & 0x00FFFFFF) | (PANEL_ALPHA << 24);
                                param.setResult(patched);
                                if (getColorPatchLogCount.incrementAndGet() <= 60) {
                                    Map<Integer, String> names = keyNamesByValue;
                                    XposedBridge.log("[TT] PANEL " + label + "("
                                            + (names != null ? names.get(key) : key) + "): "
                                            + Integer.toHexString(original) + " -> "
                                            + Integer.toHexString(patched));
                                }
                            }
                            return;
                        }

                        if (txt != null && txt.contains(key)) {
                            if (Color.alpha(original) == 255 && isDarkColor(original)) {
                                param.setResult(TEXT_COLOR_LIGHT);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("[TT] hooked " + label + Arrays.toString(method.getParameterTypes())
                    + " keyIdx=" + keyArgIndex);
        } catch (Throwable t) {
            XposedBridge.log("[TT] hook " + label + " failed: " + t);
        }
    }

    // =====================================================================
    // Окно и сканирование View-дерева
    // =====================================================================

    private static void rememberScreenHeight(Activity activity) {
        try {
            int h = activity.getResources().getDisplayMetrics().heightPixels;
            if (h > 0) screenHeightPx = h;
        } catch (Throwable ignored) {
        }
    }

    private void prepareWindow(Activity activity) {
        Window window = activity.getWindow();
        rememberScreenHeight(activity);
        window.setFormat(PixelFormat.TRANSLUCENT);
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
        window.setDimAmount(0f);
        window.setBackgroundDrawable(new ColorDrawable(WINDOW_BACKGROUND_COLOR));
        clearSystemBarScrims(window);
        hookStatusBarColor(window);
    }

    /**
     * По умолчанию DecorView рисует под статус-баром и навигацией отдельные scrim-View
     * (android:id/statusBarBackground, android:id/navigationBarBackground) сплошным
     * полупрозрачным чёрным -- это system-level слой, а не тема Telegram, поэтому
     * Theme.getColor его никак не видит. Гипотеза: именно он и есть сплошная чёрная
     * полоса сверху в списке чатов беты (стабильная сборка, видимо, сама вызывает
     * setStatusBarColor(TRANSPARENT), поэтому там проблемы нет).
     */
    private void clearSystemBarScrims(Window window) {
        try {
            window.setStatusBarColor(Color.TRANSPARENT);
        } catch (Throwable ignored) {
        }
        try {
            window.setNavigationBarColor(Color.TRANSPARENT);
        } catch (Throwable ignored) {
        }
    }

    /** android:id/statusBarBackground и android:id/navigationBarBackground -- системные id, стабильны. */
    private static int sysId(View root, String name) {
        try {
            return root.getResources().getIdentifier(name, "id", "android");
        } catch (Throwable t) {
            return 0;
        }
    }

    private void clearDecorScrimViews(View root) {
        try {
            int sbId = sysId(root, "statusBarBackground");
            int nbId = sysId(root, "navigationBarBackground");
            if (sbId != 0) {
                View v = root.findViewById(sbId);
                if (v != null) v.setBackgroundColor(Color.TRANSPARENT);
            }
            if (nbId != 0) {
                View v = root.findViewById(nbId);
                if (v != null) v.setBackgroundColor(Color.TRANSPARENT);
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] clearDecorScrimViews failed: " + t);
        }
    }

    private static final WeakHashMap<View, Boolean> LISTENER_ATTACHED = new WeakHashMap<>();
    private static volatile long lastScanTime = 0L;
    private static final long SCAN_THROTTLE_MS = 400L;

    private void applyTransparency(final Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }

        final Window window = activity.getWindow();
        rememberScreenHeight(activity);
        window.setFormat(PixelFormat.TRANSLUCENT);
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
        window.setDimAmount(0f);
        window.setBackgroundDrawable(new ColorDrawable(WINDOW_BACKGROUND_COLOR));
        clearSystemBarScrims(window);
        hookStatusBarColor(window);

        final View root = window.getDecorView();
        if (root == null) {
            return;
        }
        lastRootRef = new WeakReference<>(root);
        clearDecorScrimViews(root);

        root.post(new Runnable() {
            @Override
            public void run() {
                scanNow(root);
            }
        });

        synchronized (LISTENER_ATTACHED) {
            if (!Boolean.TRUE.equals(LISTENER_ATTACHED.get(root))) {
                LISTENER_ATTACHED.put(root, Boolean.TRUE);
                root.getViewTreeObserver().addOnGlobalLayoutListener(
                        new ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override
                            public void onGlobalLayout() {
                                long now = System.currentTimeMillis();
                                if (now - lastScanTime >= SCAN_THROTTLE_MS) {
                                    lastScanTime = now;
                                    scanNow(root);
                                }
                            }
                        });
            }
        }
    }

    private void scanNow(View root) {
        try {
            clearDecorScrimViews(root);
            stripOpaqueBackgrounds(root, root.getWidth(), root.getHeight(), 0);
        } catch (Throwable t) {
            XposedBridge.log("[TT] stripOpaqueBackgrounds failed: " + t);
        }
    }

    /**
     * Диагностика. Даже альфа 0x08 в шапке визуально ничего не поменяла -- значит,
     * скорее всего, тёмная область рисуется не через Theme.l1/w0/v0 вообще, а каким-то
     * другим View, который наши хуки не патчат. Логируем класс, альфу и границы каждого
     * View в верхних ~20% экрана (по одному разу на класс), чтобы увидеть в логе Xposed,
     * что там на самом деле рисуется.
     */
    private static final boolean DEBUG_LOG_TOP_VIEWS = false;
    private static final Set<String> loggedTopViewClasses = new HashSet<>();
    private static final Object TOP_LOG_LOCK = new Object();

    /**
     * (v21) Верхний баннер списка чатов (и такие же панели в настройках/контактах/чате) рисуется НЕ
     * стеклом и не drawColor, а методом SizeNotifierFrameLayout.drawBlurRect(Canvas, float y, Rect,
     * Paint scrim, boolean top) и его переопределениями в наследниках (DialogsActivity$ContentView,
     * ChatActivityFragmentView, SettingsActivity$1, ContactsActivity$5 ...): размытый снимок контента
     * (BitmapShader) + scrim-краска через Canvas.drawRect(Rect, Paint). Именно перегрузку drawRect(Rect,
     * Paint) наши хуки не трогали, и эти draw'ы не опознать по цвету (там шейдер и alpha < 255).
     * Поэтому глушим сам метод. Ищется структурно: void-метод с параметрами
     * (Canvas, float, Rect, Paint, boolean[, float|int]) у любого FrameLayout-наследника, который
     * попал в дерево View. false -- вернуть оригинальную отрисовку баннеров.
     * (v22) В 13.4.x проверено по dex: метод называется I/J (имя drawBlurRect вырезано R8), сигнатуры
     * те же -- (Canvas,F,Rect,Paint,Z) и (Canvas,F,Rect,Paint,Z,I), так что поиск по сигнатуре работает.
     */
    private static final boolean NEUTRALIZE_BLUR_RECT_BARS = true;
    private static final Set<Class<?>> blurRectChecked =
            Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());
    private static final Set<Method> blurRectHooked = new HashSet<>();
    private static final Object BLUR_RECT_LOCK = new Object();

    private static boolean isBlurRectSignature(Method m) {
        if (m.getReturnType() != void.class) return false;
        int mod = m.getModifiers();
        if (Modifier.isStatic(mod) || Modifier.isAbstract(mod)) return false;
        Class<?>[] p = m.getParameterTypes();
        if (p.length != 5 && p.length != 6) return false;
        if (p[0] != Canvas.class || p[1] != float.class || p[2] != Rect.class
                || p[3] != Paint.class || p[4] != boolean.class) return false;
        return p.length == 5 || p[5] == float.class || p[5] == int.class;
    }

    /** Один раз на класс View: проходит по цепочке суперклассов и глушит найденные drawBlurRect. */
    private static void maybeHookBlurRect(Class<?> viewClass) {
        if (!NEUTRALIZE_BLUR_RECT_BARS) return;
        if (!blurRectChecked.add(viewClass)) return;
        Class<?> k = viewClass;
        while (k != null && k != FrameLayout.class && k != Object.class) {
            try {
                for (Method m : k.getDeclaredMethods()) {
                    if (!isBlurRectSignature(m)) continue;
                    synchronized (BLUR_RECT_LOCK) {
                        if (!blurRectHooked.add(m)) continue;
                    }
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(null);
                        }
                    });
                    XposedBridge.log("[TT] neutralized drawBlurRect: " + k.getName() + "." + m.getName()
                            + Arrays.toString(m.getParameterTypes()) + " (view " + viewClass.getName() + ")");
                }
            } catch (Throwable t) {
                XposedBridge.log("[TT] maybeHookBlurRect failed on " + k.getName() + ": " + t);
            }
            k = k.getSuperclass();
        }
    }

    /**
     * Нейтрализация "источника" для блюра у кастомного Drawable-фона стеклянных панелей
     * (найденного через bg в обходе дерева View). Структурно не зависит от обфусцированных
     * имён: у такого Drawable находится поле интерфейсного типа (в разборе байткода 12.10.6
     * это поле было типа Lfh/a; -- аналог BlurredBackgroundSource из открытых имён 12.4.0,
     * с методом draw(Canvas,float,float,float,float)). Из этого поля берём РЕАЛЬНЫЙ объект-
     * источник (какая бы под-реализация там ни была) и глушим у его класса метод с такой
     * сигнатурой -- это и есть то, что блюрится, и что, судя по всему, никогда не содержит
     * ваши обои (Telegram блюрит собственный захваченный контент, а не системные обои за окном).
     */
    private static final Set<Class<?>> neutralizedSourceClasses = new HashSet<>();
    private static final Map<Class<?>, Integer> sourceScanAttempts = new HashMap<>();
    private static final int MAX_SOURCE_SCAN_ATTEMPTS = 5;
    private static final Object SOURCE_NEUTRALIZE_LOCK = new Object();

    private void neutralizeBlurSource(Drawable bg) {
        if (bg == null || bg instanceof ColorDrawable) return;
        Class<?> bgClass = bg.getClass();
        synchronized (SOURCE_NEUTRALIZE_LOCK) {
            if (neutralizedSourceClasses.contains(bgClass)) return;
            int attempts = sourceScanAttempts.containsKey(bgClass) ? sourceScanAttempts.get(bgClass) : 0;
            if (attempts >= MAX_SOURCE_SCAN_ATTEMPTS) return;
            sourceScanAttempts.put(bgClass, attempts + 1);
        }
        try {
            boolean foundAny = false;
            Class<?> c = bgClass;
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive() || ft.getName().startsWith("java.")
                            || ft.getName().startsWith("android.graphics.")
                            || ft.getName().startsWith("android.util.")) continue;
                    f.setAccessible(true);
                    Object value;
                    try {
                        value = f.get(bg);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (value == null) continue;
                    String label = bgClass.getName() + "." + f.getName();
                    if (neutralizeDrawMethod(value.getClass(), label)) {
                        foundAny = true;
                    }
                    if (neutralizeLiquidGlassTint(value.getClass(), label)) {
                        foundAny = true;
                    }
                }
                c = c.getSuperclass();
            }
            if (foundAny) {
                synchronized (SOURCE_NEUTRALIZE_LOCK) {
                    neutralizedSourceClasses.add(bgClass);
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] neutralizeBlurSource failed for " + bgClass.getName() + ": " + t);
        }
    }

    /**
     * Точечная замена широкому BLEND-хуку на Theme.changeBrightness (он же l1): та функция
     * универсальная и используется по всему приложению для десятков целей (в т.ч. для фона
     * карточек-групп в настройках AyuGram -- "ff1a1c1f", полностью непрозрачный, легитимный
     * цвет, который BLEND-хук раньше обнулял вслепую, отсюда и серость в настройках). Здесь
     * же мы нашли объект, который уже через поле известного нам Drawable-фона (ch.e) -- если
     * у его класса одновременно есть поля RenderEffect, RenderNode И RuntimeShader, это и есть
     * сам объект "стекла" (LiquidGlassEffect), а не общая утилита. У него ищем метод update
     * вида (много float, опционально последний int -- цвет тонировки) и зануляем ТОЛЬКО этот
     * int-параметр -- то есть тушим тонировку именно стекла, не трогая ничего больше в приложении.
     */
    private static final Set<Class<?>> neutralizedTintClasses = new HashSet<>();

    private boolean neutralizeLiquidGlassTint(Class<?> candidate, String fieldLabel) {
        synchronized (SOURCE_NEUTRALIZE_LOCK) {
            if (neutralizedTintClasses.contains(candidate)) return true;
        }
        try {
            boolean hasRenderEffect = false, hasRenderNode = false, hasRuntimeShader = false;
            for (Field f : candidate.getDeclaredFields()) {
                String tn = f.getType().getName();
                if (tn.equals("android.graphics.RenderEffect")) hasRenderEffect = true;
                else if (tn.equals("android.graphics.RenderNode")) hasRenderNode = true;
                else if (tn.equals("android.graphics.RuntimeShader")) hasRuntimeShader = true;
            }
            if (!hasRenderEffect || !hasRenderNode || !hasRuntimeShader) return false;

            boolean hookedAny = false;
            for (Method m : candidate.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length < 8) continue;
                int floatCount = 0;
                boolean trailingInt = p[p.length - 1] == int.class;
                int floatSpan = trailingInt ? p.length - 1 : p.length;
                boolean allFloat = true;
                for (int i = 0; i < floatSpan; i++) {
                    if (p[i] != float.class) { allFloat = false; break; }
                    floatCount++;
                }
                if (!allFloat || floatCount < 7) continue;
                if (!trailingInt) continue; // нет цветового параметра -- нечего тушить в этой сборке
                final int colorIdx = p.length - 1;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.args[colorIdx] = 0;
                    }
                });
                XposedBridge.log("[TT] neutralized liquid glass tint: " + candidate.getName()
                        + "." + m.getName() + " (via " + fieldLabel + ")");
                hookedAny = true;
            }
            if (hookedAny) {
                synchronized (SOURCE_NEUTRALIZE_LOCK) {
                    neutralizedTintClasses.add(candidate);
                }
            }
            return hookedAny;
        } catch (Throwable t) {
            XposedBridge.log("[TT] neutralizeLiquidGlassTint failed for " + candidate.getName() + ": " + t);
            return false;
        }
    }

    private boolean neutralizeDrawMethod(Class<?> sourceClass, String fieldLabel) {
        synchronized (SOURCE_NEUTRALIZE_LOCK) {
            if (neutralizedSourceClasses.contains(sourceClass)) return true;
        }
        boolean hookedAny = false;
        try {
            for (Method m : sourceClass.getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() != void.class || p.length != 5) continue;
                if (p[0] != Canvas.class) continue;
                boolean allFloat = true;
                for (int i = 1; i < 5; i++) if (p[i] != float.class) { allFloat = false; break; }
                if (!allFloat) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.setResult(null);
                    }
                });
                XposedBridge.log("[TT] neutralized blur source draw: " + sourceClass.getName()
                        + "." + m.getName() + " (via " + fieldLabel + ")");
                hookedAny = true;
            }
        } catch (Throwable t) {
            XposedBridge.log("[TT] neutralizeDrawMethod failed for " + sourceClass.getName() + ": " + t);
        }
        if (hookedAny) {
            synchronized (SOURCE_NEUTRALIZE_LOCK) {
                neutralizedSourceClasses.add(sourceClass);
            }
        }
        return hookedAny;
    }

    private void debugLogTopView(View view, Drawable bg, int rootHeight) {
        if (!DEBUG_LOG_TOP_VIEWS) return;
        try {
            if (view.getTop() > rootHeight * 0.20f) return;
            String cls = view.getClass().getName();
            synchronized (TOP_LOG_LOCK) {
                if (!loggedTopViewClasses.add(cls)) return;
            }
            String bgInfo = "null";
            if (bg != null) {
                bgInfo = bg.getClass().getName();
                if (bg instanceof ColorDrawable) {
                    bgInfo += " color=" + Integer.toHexString(((ColorDrawable) bg).getColor());
                }
            }
            XposedBridge.log("[TT][DIAG] top=" + view.getTop() + " h=" + view.getHeight()
                    + " w=" + view.getWidth() + " viewAlpha=" + viewAlphaOf(view)
                    + " class=" + cls + " bg=" + bgInfo);
        } catch (Throwable ignored) {
        }
    }

    private float viewAlphaOf(View v) {
        try {
            return (Float) View.class.getMethod("getAlpha").invoke(v);
        } catch (Throwable t) {
            return -1f;
        }
    }

    /**
     * Раньше stripOpaqueBackgrounds перекрашивал КАЖДЫЙ View заново на КАЖДУЮ перекладку
     * экрана, без какой-либо памяти -- включая уже обработанные, ничего не изменившиеся View.
     * На большом дереве (новая AyuGram, заметно больше предыдущей по числу классов) это,
     * похоже, превращалось в самоподдерживающийся цикл: наши же setBackgroundColor/setAlpha
     * инвалидируют View, что может спровоцировать новую перекладку, которая запускает новый
     * проход с теми же вызовами -- и так без остановки, подвешивая UI-поток. Теперь запоминаем
     * для каждого View, какой именно объект-фон (Drawable, по identity) мы для него уже видели
     * и обработали, и повторно трогаем View только если его фон реально сменился.
     */
    private static final WeakHashMap<View, Drawable> STRIPPED_SEEN_BG = new WeakHashMap<>();

    private void stripOpaqueBackgrounds(View view, int rootWidth, int rootHeight, int depth) {
        if (view == null || depth > 40) {
            return;
        }

        if (view instanceof FrameLayout) {
            maybeHookBlurRect(view.getClass());
        }

        Drawable bg = view.getBackground();
        boolean alreadySeen;
        synchronized (STRIPPED_SEEN_BG) {
            alreadySeen = STRIPPED_SEEN_BG.get(view) == bg;
        }

        if (!alreadySeen) {
            debugLogTopView(view, bg, rootHeight);
            // Стеклянные панели всегда у верхнего края экрана, так что дорогую рефлексию
            // имеет смысл гонять только там же, где и диагностику.
            if (view.getTop() <= rootHeight * 0.20f) {
                neutralizeBlurSource(bg);
            }

            if (bg != null && isBlurDrawable(bg)) {
                try {
                    bg.mutate().setAlpha(BLUR_ALPHA);
                } catch (Throwable ignored) {
                }
            } else if (bg != null && isEffectivelyOpaque(bg)) {
                boolean fullWidth = view.getWidth() >= rootWidth * 0.85f;
                boolean fullHeight = view.getHeight() >= rootHeight * 0.85f;
                if (fullWidth && fullHeight) {
                    try {
                        if (bg instanceof ColorDrawable) {
                            view.setBackgroundColor(WINDOW_BACKGROUND_COLOR);
                        } else {
                            bg.mutate().setAlpha(ALPHA);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            // Запоминаем фон ПОСЛЕ возможного патча -- setBackgroundColor подменяет сам
            // объект Drawable на новый, поэтому сравнивать на следующем проходе нужно
            // с итоговым состоянием, а не с тем, что было до патча (иначе memoization
            // никогда бы не срабатывала и мы продолжали бы патчить по кругу).
            Drawable finalBg = view.getBackground();
            synchronized (STRIPPED_SEEN_BG) {
                STRIPPED_SEEN_BG.put(view, finalBg);
            }
        }

        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            int count = group.getChildCount();
            for (int i = 0; i < count; i++) {
                stripOpaqueBackgrounds(group.getChildAt(i), rootWidth, rootHeight, depth + 1);
            }
        }
    }

    private boolean isEffectivelyOpaque(Drawable d) {
        if (d instanceof ColorDrawable) {
            return Color.alpha(((ColorDrawable) d).getColor()) == 255;
        }
        return d.getOpacity() == PixelFormat.OPAQUE;
    }

    /**
     * Блюр-drawable определяется по имени класса. В обфусцированных сборках
     * имя может быть коротким и не содержать "blur" -- тогда этот путь не сработает,
     * и шапку/стекло прикрывают только Theme.getColor и View/Canvas-хуки.
     */
    private boolean isBlurDrawable(Drawable d) {
        return d.getClass().getName().toLowerCase().contains("blur");
    }
}
