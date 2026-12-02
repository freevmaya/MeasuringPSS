// app/src/main/java/vmaya/para/measuringpss/DistanceCalibration.java
package vmaya.para.measuringpss;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Калибровка лазерного дальномера по таблице замеров "лазер -> эталон".
 *
 * Таблица — двухколоночный CSV: первая колонка — показание лазера (мм),
 * вторая — эталонное значение (мм, рулетка). Разделитель ячеек — табуляция
 * или точка с запятой. Строки с нечисловым содержимым (заголовки) пропускаются.
 *
 * Внутри диапазона таблицы — монотонный кубический сплайн (PCHIP,
 * Fritsch–Carlson): проходит точно через все точки, не создаёт ложных
 * изгибов между редкими точками. Вне диапазона — линейная экстраполяция
 * по двум крайним точкам соответствующей стороны.
 *
 * Слои коррекции: калибровка применяется в САМОМ НАЧАЛЕ конвейера,
 * до distance_add и до динамической (MAD) коррекции.
 */
public class DistanceCalibration {
    public static final String TAG = "DistanceCalibration";

    // Разделитель ячеек калибровочной таблицы: табуляция или точка с запятой
    private static final String CELL_SPLIT_REGEX = "[\\t;]+";
    // Минимум точек для построения сплайна
    private static final int MIN_POINTS = 2;

    private static DistanceCalibration instance;

    // Точки калибровки: [x = показание лазера (мм), y = эталон (мм)], отсортированы по x
    private final List<double[]> points = new ArrayList<>();
    // Наклоны сплайна (PCHIP) в точках; null пока не построен или точек < 2
    private double[] slopes;

    private boolean enabled = true;
    private String sourceName = "";

    private DistanceCalibration() {
    }

    public static synchronized DistanceCalibration getInstance() {
        if (instance == null) {
            instance = new DistanceCalibration();
        }
        return instance;
    }

    /**
     * Загружает калибровку при запуске приложения и при смене настроек:
     * пользовательский файл, если задан и читается, иначе встроенная таблица.
     * Не бросает исключений — замеры не должны останавливаться из-за калибровки.
     */
    public synchronized void initialize(Context context, AppSettings settings) {
        this.enabled = settings.isCalibrationEnabled();
        String uriString = settings.getCalibrationUri();

        if (uriString != null && !uriString.isEmpty()) {
            try {
                Uri uri = Uri.parse(uriString);
                if (loadFromUriInternal(context, uri)) {
                    this.sourceName = getDisplayName(context, uri);
                    Log.d(TAG, "Калибровка из файла: " + sourceName
                            + ", точек: " + points.size());
                    return;
                }
                Log.w(TAG, "Не удалось прочитать калибровку из файла, откат на встроенную");
            } catch (Exception e) {
                Log.w(TAG, "Ошибка загрузки калибровки из файла: " + uriString, e);
            }
        }

        loadDefault(context);
    }

    /**
     * Загружает встроенную таблицу из res/raw/calibration_default.csv.
     */
    public synchronized boolean loadDefault(Context context) {
        try (InputStream in = context.getResources().openRawResource(R.raw.calibration_default)) {
            List<double[]> parsed = parsePoints(in);
            if (parsed == null) {
                Log.e(TAG, "Встроенная калибровочная таблица некорректна");
                return false;
            }
            applyPoints(parsed);
            this.sourceName = "встроенная";
            Log.d(TAG, "Загружена встроенная калибровка, точек: " + points.size());
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Ошибка чтения встроенной калибровки", e);
            return false;
        }
    }

    /**
     * Загружает пользовательскую калибровку по URI. Возвращает true при успехе.
     */
    public synchronized boolean loadFromUri(Context context, Uri uri) {
        boolean loaded = loadFromUriInternal(context, uri);
        if (loaded) {
            this.sourceName = getDisplayName(context, uri);
            Log.d(TAG, "Загружена пользовательская калибровка: " + sourceName
                    + ", точек: " + points.size());
        }
        return loaded;
    }

    /**
     * Загружает калибровку из текстовой таблицы, полученной по BLE от ESP32.
     * Формат строк: "x<табуляция или ;>y". Возвращает true при успехе.
     * Признак включённости (enabled) не меняется — им управляют настройки.
     */
    public synchronized boolean loadFromString(String text, String sourceName) {
        if (text == null || text.trim().isEmpty()) {
            return false;
        }
        List<double[]> parsed = parsePointsFromString(text);
        if (parsed == null) {
            Log.w(TAG, "Калибровка от ESP32 некорректна: меньше " + MIN_POINTS + " валидных точек");
            return false;
        }
        applyPoints(parsed);
        this.sourceName = sourceName;
        Log.d(TAG, "Загружена калибровка от ESP32, точек: " + points.size());
        return true;
    }

    private List<double[]> parsePointsFromString(String text) {
        List<double[]> raw = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            String[] cells = line.trim().split(CELL_SPLIT_REGEX);
            if (cells.length < 2) {
                continue;
            }
            try {
                double x = Double.parseDouble(cells[0].trim().replace(',', '.'));
                double y = Double.parseDouble(cells[1].trim().replace(',', '.'));
                if (x <= 0 || y <= 0) {
                    continue;
                }
                raw.add(new double[]{x, y});
            } catch (NumberFormatException e) {
                // нечисловая строка (заголовок) — пропускаем
            }
        }
        if (raw.size() < MIN_POINTS) {
            return null;
        }
        Collections.sort(raw, new Comparator<double[]>() {
            @Override
            public int compare(double[] a, double[] b) {
                return Double.compare(a[0], b[0]);
            }
        });
        return raw;
    }

    private boolean loadFromUriInternal(Context context, Uri uri) {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                return false;
            }
            List<double[]> parsed = parsePoints(in);
            if (parsed == null) {
                return false;
            }
            applyPoints(parsed);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Не удалось прочитать файл калибровки: " + uri, e);
            return false;
        }
    }

    private void applyPoints(List<double[]> parsed) {
        points.clear();
        points.addAll(parsed);
        buildSlopes();
    }

    public synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public synchronized boolean isEnabled() {
        return enabled;
    }

    public synchronized String getSourceName() {
        return sourceName;
    }

    public synchronized int getPointCount() {
        return points.size();
    }

    /**
     * Краткое описание активной калибровки для статуса/настроек,
     * например: "встроенная, 12 точек, 90–1420 мм".
     */
    public synchronized String getStatusSummary() {
        if (points.isEmpty()) {
            return "нет данных";
        }
        int min = (int) Math.round(points.get(0)[0]);
        int max = (int) Math.round(points.get(points.size() - 1)[0]);
        String source = sourceName.isEmpty() ? "таблица" : sourceName;
        return String.format("%s, %d точек, %d–%d мм", source, points.size(), min, max);
    }

    /**
     * Главная точка применения: переводит показание лазера в исправленное
     * расстояние. Вызывается ДО distance_add и динамической коррекции.
     */
    public synchronized int correct(int rawDistance) {
        if (!enabled || points.isEmpty()) {
            return rawDistance;
        }

        double x = rawDistance;
        double y;
        int n = points.size();

        if (n == 1) {
            y = points.get(0)[1] + (x - points.get(0)[0]);
        } else if (x <= points.get(0)[0]) {
            y = linearExtrapolate(x, 0, 1);
        } else if (x >= points.get(n - 1)[0]) {
            y = linearExtrapolate(x, n - 2, n - 1);
        } else {
            int i = findSegmentIndex(x);
            y = evaluatePchip(x, i);
        }

        int corrected = (int) Math.round(y);
        if (Math.abs(corrected - rawDistance) > 200) {
            Log.w(TAG, "Калибровка изменила значение более чем на 200 мм: "
                    + rawDistance + " -> " + corrected);
        }
        return corrected;
    }

    /**
     * Линейная экстраполяция по двум точкам iA и iB (крайние точки таблицы).
     */
    private double linearExtrapolate(double x, int iA, int iB) {
        double xA = points.get(iA)[0];
        double yA = points.get(iA)[1];
        double xB = points.get(iB)[0];
        double yB = points.get(iB)[1];
        if (xB == xA) {
            return yA;
        }
        return yA + (x - xA) * (yB - yA) / (xB - xA);
    }

    /**
     * Бинарный поиск сегмента i: points[i].x <= x < points[i+1].x.
     */
    private int findSegmentIndex(double x) {
        int lo = 0;
        int hi = points.size() - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) / 2;
            if (points.get(mid)[0] <= x) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * Значение монотонного кубического сплайна (Hermite) в сегменте i.
     */
    private double evaluatePchip(double x, int i) {
        double xA = points.get(i)[0];
        double yA = points.get(i)[1];
        double xB = points.get(i + 1)[0];
        double yB = points.get(i + 1)[1];

        double h = xB - xA;
        double t = (x - xA) / h;
        double t2 = t * t;
        double t3 = t2 * t;

        double h00 = 2 * t3 - 3 * t2 + 1;
        double h10 = t3 - 2 * t2 + t;
        double h01 = -2 * t3 + 3 * t2;
        double h11 = t3 - t2;

        return h00 * yA
                + h10 * h * slopes[i]
                + h01 * yB
                + h11 * h * slopes[i + 1];
    }

    /**
     * Наклоны по Fritsch–Carlson: сплайн монотонный, через все точки.
     */
    private void buildSlopes() {
        int n = points.size();
        if (n < MIN_POINTS) {
            slopes = null;
            return;
        }

        double[] dx = new double[n - 1];
        double[] dy = new double[n - 1];
        double[] secant = new double[n - 1];
        for (int i = 0; i < n - 1; i++) {
            dx[i] = points.get(i + 1)[0] - points.get(i)[0];
            dy[i] = points.get(i + 1)[1] - points.get(i)[1];
            secant[i] = dy[i] / dx[i];
        }

        slopes = new double[n];
        slopes[0] = secant[0];
        slopes[n - 1] = secant[n - 2];

        for (int i = 1; i < n - 1; i++) {
            if (secant[i - 1] * secant[i] <= 0) {
                // локальный экстремум: плоская точка, без выбросов
                slopes[i] = 0;
            } else {
                double w1 = 2 * dx[i] + dx[i - 1];
                double w2 = dx[i] + 2 * dx[i - 1];
                slopes[i] = (w1 + w2) / (w1 / secant[i - 1] + w2 / secant[i]);
            }
        }
    }

    /**
     * Парсит поток калибровочной таблицы. Разделитель — табуляция или точка
     * с запятой (иначе — например запятая в дробях — не трогаем: запятая
     * заменяется на точку в числе). Заголовки и мусор пропускаются.
     * Возвращает отсортированный список без повторов по x или null,
     * если валидных точек меньше MIN_POINTS.
     */
    public static List<double[]> parsePoints(InputStream inputStream) {
        List<double[]> raw = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                String[] cells = line.split(CELL_SPLIT_REGEX);
                if (cells.length < 2) {
                    continue;
                }
                try {
                    double x = Double.parseDouble(cells[0].trim().replace(',', '.'));
                    double y = Double.parseDouble(cells[1].trim().replace(',', '.'));
                    if (x <= 0 || y <= 0) {
                        continue;
                    }
                    raw.add(new double[]{x, y});
                } catch (NumberFormatException e) {
                    // нечисловая строка (заголовок) — пропускаем
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Ошибка чтения калибровочной таблицы", e);
            return null;
        }

        if (raw.size() < MIN_POINTS) {
            Log.w(TAG, "В калибровочной таблице меньше " + MIN_POINTS + " валидных точек");
            return null;
        }

        // Сортировка по x
        Collections.sort(raw, new Comparator<double[]>() {
            @Override
            public int compare(double[] a, double[] b) {
                return Double.compare(a[0], b[0]);
            }
        });

        // Повторы по x усредняем
        List<double[]> result = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            double x = raw.get(i)[0];
            double sumY = raw.get(i)[1];
            int count = 1;
            while (i + 1 < raw.size() && raw.get(i + 1)[0] == x) {
                i++;
                sumY += raw.get(i)[1];
                count++;
            }
            result.add(new double[]{x, sumY / count});
        }
        return result;
    }

    /**
     * Человекочитаемое имя файла из URI (для статуса и summary настроек).
     */
    private String getDisplayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Не удалось получить имя файла калибровки", e);
        }
        return uri.getLastPathSegment() != null ? uri.getLastPathSegment() : "файл";
    }
}
