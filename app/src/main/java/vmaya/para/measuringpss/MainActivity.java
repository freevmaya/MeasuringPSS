// app/src/main/java/vmaya/para/measuringpss/MainActivity.java
package vmaya.para.measuringpss;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import android.widget.Toast;
import androidx.documentfile.provider.DocumentFile;
import android.bluetooth.BluetoothStatusCodes;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.gson.Gson;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";

    // UUID из вашего кода ESP32
    private static final UUID SERVICE_UUID = UUID.fromString("4e292be3-71e6-4ca1-a06e-b1b3660df15c");
    private static final UUID NOTIFY_UUID = UUID.fromString("087dde8f-83e6-4f77-b9b0-7e966a7706a8");
    // UUID характеристики калибровочной таблицы ESP32 (совпадает со скетчем)
    private static final UUID CALIB_UUID = UUID.fromString("8b1c3a10-4f2e-4d7a-9c65-2e0f1a3b5c77");
    // ДОБАВЛЕНО: стандартный UUID CCCD
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    // ==================== ДЕВИАЦИЯ РАССТОЯНИЯ (скользящее окно 10 с) ====================

    // Окно девиации в миллисекундах
    private static final long DEVIATION_WINDOW_MS = 10_000L;
    // Постоянная времени затухания веса: через каждые TAU_MS возраст записи
    // теряет ~63% относительного веса. 4000 мс => замер 10-секундной давности
    // весит ~8% от свежего.
    private static final double DEVIATION_WEIGHT_TAU_MS = 4000.0;

    // Скользящий буфер сырых (до калибровки) расстояний: [время мс, расстояние мм]
    private final List<long[]> rawDistanceWindow = new ArrayList<>();

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt bluetoothGatt;
    private boolean isConnected = false;
    private boolean isScanning = false;
    private int globalDynamicDistanceAdd = 0;

    private TextView tvStatus;
    private TextView tvWeightDistance;
    private TextView tvDeviation;
    private TableLayout tableLimitData;
    private ScrollView limitDataScrollView;
    private Button btnScan;
    private Button btnSettings;
    private Button btnClear;

    private Gson gson = new Gson();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothDevice currentDevice;

    // Буфер для накопления данных
    private final StringBuilder jsonBuffer = new StringBuilder();

    // Список для хранения записей предельных данных
    private final List<DataSample> limitDataList = new ArrayList<>();

    // Для работы с CSV таблицей
    private int currentRowIndex = 0;
    private int currentColumnIndex = 0;
    private boolean isTableDataExhausted = false;

    // Очередь измерений для режима "Две консоли"
    private final List<MeasurementTarget> measurementQueue = new ArrayList<>();
    private int currentQueueIndex = 0;

    private static final int REQUEST_PERMISSIONS = 1;

    // Экземпляры классов
    private AppSettings appSettings;
    private AppState appState = new AppState();

    private PowerManager.WakeLock wakeLock;
    private PowerManager powerManager;

    private final List<Double> weightOverLimitBuffer = new ArrayList<>();
    private final List<Integer> distanceBuffer = new ArrayList<>();
    private double lastCsvValue = 0.0;
    private SoundManager soundManager;

    // Переменная для хранения динамически вычисленной коррекции расстояния для каждого ряда (колонки)
    private Map<Integer, Integer> dynamicDistanceAddMap = new HashMap<>();

    // Внутренний класс для хранения цели измерения
    private static class MeasurementTarget {
        int col;
        int row;
        String side; // "l" или "r"

        MeasurementTarget(int col, int row, String side) {
            this.col = col;
            this.row = row;
            this.side = side != null ? side : "";
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);

        // Инициализация настроек
        appSettings = new AppSettings(this);

        // инициализация калибровки дальномера
        // (пользовательская таблица из настроек или встроенная)
        DistanceCalibration.getInstance().initialize(this, appSettings);

        // Инициализация UI
        tvStatus = findViewById(R.id.tvStatus);
        tvWeightDistance = findViewById(R.id.tvWeightDistance);
        tvDeviation = findViewById(R.id.tvDeviation);
        tableLimitData = findViewById(R.id.tableLimitData);
        limitDataScrollView = findViewById(R.id.limitDataScrollView);
        btnScan = findViewById(R.id.btnScan);
        btnSettings = findViewById(R.id.btnSettings);
        btnClear = findViewById(R.id.btnClear);

        // Применение настроек
        updateUIFromSettings();

        // Инициализация Bluetooth
        BluetoothManager bluetoothManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bluetoothAdapter = bluetoothManager.getAdapter();

        if (bluetoothAdapter == null) {
            tvStatus.setText("❌ Bluetooth не поддерживается");
            Toast.makeText(this, "Bluetooth не поддерживается", Toast.LENGTH_LONG).show();
            return;
        }

        if (!bluetoothAdapter.isEnabled()) {
            tvStatus.setText("⚠️ Включите Bluetooth");
            Toast.makeText(this, "Пожалуйста, включите Bluetooth", Toast.LENGTH_LONG).show();
        }

        bleScanner = bluetoothAdapter.getBluetoothLeScanner();

        // Проверка разрешений
        checkPermissions();

        // Обработчики кнопок
        btnScan.setOnClickListener(v -> manualStartScan());
        btnSettings.setOnClickListener(v -> openSettings());
        btnClear.setOnClickListener(v -> clearLimitData());

        // Новая кнопка статистики
        View btnStatistics = findViewById(R.id.btnStatistics);
        btnStatistics.setOnClickListener(v -> openStatistics());

        // Обновляем состояние кнопок
        updateUI(false);

        // Устанавливаем начальный статус
        updateStatusForCurrentTarget();

        View btnDataTable = findViewById(R.id.btnDataTable);
        btnDataTable.setOnClickListener(v -> openDataTable());

        Button btnSaveDiff = findViewById(R.id.btnSaveDiff);
        btnSaveDiff.setOnClickListener(v -> saveDiffData());

        soundManager = SoundManager.getInstance(this);
        handler.postDelayed(() -> {
            if (soundManager != null) {
                soundManager.testSound();
            }
        }, 1000);
    }

    /**
     * Открывает активность со статистикой по группам
     */
    private void openStatistics() {
        StatisticsDataHolder.getInstance().setDataSamples(limitDataList);
        Intent intent = new Intent(this, StatisticsActivity.class);
        startActivity(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateUIFromSettings();
        updateWakeLockState();

        // Если есть подключение — обновляем статус
        if (isConnected && currentDevice != null) {
            tvStatus.setText("✅ Подключено к " + currentDevice.getName());
        }

        // Если нет соединения — автоматически запускаем сканирование
        if (!isConnected) {
            handler.postDelayed(() -> {
                if (!isConnected && !isScanning) {
                    tvStatus.setText("🔍 Автоматический поиск устройства...");
                    startScan();
                }
            }, 500);
        }

        // Перестраиваем очередь, если CSV загружен
        DataManager dataManager = DataManager.getInstance();
        if (dataManager.isCsvLoaded()) {
            if (measurementQueue.isEmpty() || currentQueueIndex >= measurementQueue.size()) {
                buildMeasurementQueue();
                if (!measurementQueue.isEmpty()) {
                    updateStatusForCurrentTarget();
                } else {
                    tvStatus.setText("⚠️ Нет данных для измерений. Загрузите CSV.");
                }
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        releaseWakeLock();
    }

    /**
     * Обновляет состояние WakeLock в зависимости от настроек
     */
    private void updateWakeLockState() {
        if (appSettings.isKeepScreenOn()) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
    }

    /**
     * Захватывает WakeLock, чтобы экран не гас
     */
    private void acquireWakeLock() {
        if (wakeLock == null || !wakeLock.isHeld()) {
            if (powerManager != null) {
                wakeLock = powerManager.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "MeasuringPSS::WakeLock"
                );
                wakeLock.acquire(10 * 60 * 1000L);
            }
        }
    }

    /**
     * Освобождает WakeLock, чтобы экран мог гаснуть
     */
    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            wakeLock = null;
        }
    }

    private void openDataTable() {
        Intent intent = new Intent(this, DataTableActivity.class);
        startActivity(intent);
    }

    /**
     * Сохраняет diff значения из DataSample в CSV файл.
     * Формат: Индекс,Ном. нижн.,Превышение,Расчет,Разница
     *
     * ИЗМЕНЕНО:
     * - теперь сохраняет и без загруженного CSV;
     * - без CSV имя файла: measuring_<метод>_YYYYMMDD_HHmm.csv, сохранение в Downloads;
     * - без CSV колонка "Расчет" содержит только distance, "Разница" — прочерк.
     * - при источнике "каталог" (currentFileUri == null) сохраняем в Downloads.
     */
    private void saveDiffData() {
        DataManager dataManager = DataManager.getInstance();

        if (limitDataList.isEmpty()) {
            Toast.makeText(this, "Нет данных для сохранения. Дождитесь записей.", Toast.LENGTH_LONG).show();
            return;
        }

        boolean hasCsvData = dataManager.isCsvLoaded();
        Uri originalUri = hasCsvData ? dataManager.getCurrentFileUri() : null;
        boolean isCatalogSource = hasCsvData && originalUri == null;

        // Формируем имя файла
        String newFileName;
        if (hasCsvData) {
            String originalFileName = dataManager.getCurrentFileName();
            if (originalFileName != null && originalFileName.contains(".")) {
                int dotIndex = originalFileName.lastIndexOf('.');
                newFileName = originalFileName.substring(0, dotIndex) + "_diff" + originalFileName.substring(dotIndex);
            } else {
                newFileName = originalFileName + "_diff.csv";
            }
        } else {
            // Без CSV: measuring_<номер метода>_YYYYMMDD_HHmm.csv
            String timestamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
            newFileName = "measuring_" + getMeasurementMethodNumber() + "_" + timestamp + ".csv";
        }

        // Формируем содержимое CSV
        StringBuilder csvContent = new StringBuilder();
        csvContent.append("Индекс,Ном. нижн.,Превышение,Расчет,Разница\n");
        for (DataSample sample : limitDataList) {
            String fullIndex = sample.getFullIndex();
            String lowerTierNumber = sample.getLowerTierNumber() != 0 ? String.valueOf(sample.getLowerTierNumber()) : "";
            String weightOverLimit = String.valueOf(sample.getWeight());

            String calculation;
            String diff;
            if (hasCsvData && sample.getTargetWeight() != 0) {
                calculation = String.format("%d - %d", sample.getDistance(), sample.getTargetWeight());
                diff = String.format("%.0f", sample.getDiff());
            } else {
                // Без CSV (или targetWeight == 0): показываем только измеренное расстояние, разницы нет
                calculation = String.valueOf(sample.getDistance());
                diff = "—";
            }

            csvContent.append(fullIndex).append(",")
                    .append(lowerTierNumber).append(",")
                    .append(weightOverLimit).append(",")
                    .append(calculation).append(",")
                    .append(diff).append("\n");
        }

        boolean success;
        if (hasCsvData && !isCatalogSource) {
            // Источник — файл: сохраняем рядом с оригиналом
            success = saveFile(originalUri, newFileName, csvContent.toString());
        } else {
            // Источник — каталог или CSV не загружен: сохраняем в Downloads
            success = saveFileLegacy(newFileName, csvContent.toString());
        }

        if (success) {
            Toast.makeText(this, "Файл сохранен: " + newFileName, Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "Ошибка при сохранении файла.", Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Возвращает номер текущей методики замера (1..6).
     * Соответствует method_1..method_6.
     */
    private int getMeasurementMethodNumber() {
        String method = appSettings.getMeasurementMethod();
        if (AppSettings.MEASUREMENT_METHOD_1.equals(method)) {
            return 1;
        } else if (AppSettings.MEASUREMENT_METHOD_2.equals(method)) {
            return 2;
        } else if (AppSettings.MEASUREMENT_METHOD_3.equals(method)) {
            return 3;
        } else if (AppSettings.MEASUREMENT_METHOD_4.equals(method)) {
            return 4;
        } else if (AppSettings.MEASUREMENT_METHOD_5.equals(method)) {
            return 5;
        } else if (AppSettings.MEASUREMENT_METHOD_6.equals(method)) {
            return 6;
        }
        return 1;
    }

    /**
     * Сохраняет файл в ту же папку, что и исходный файл, используя DocumentFile.
     */
    private boolean saveFile(Uri originalFileUri, String fileName, String content) {
        DocumentFile originalDocumentFile = DocumentFile.fromSingleUri(this, originalFileUri);
        DocumentFile parentFolder = originalDocumentFile.getParentFile();
        String fileNameFull = fileName;
        if (parentFolder != null)
            fileNameFull = parentFolder.getName() + "-" + fileName;

        if (originalDocumentFile == null || !originalDocumentFile.exists()) {
            return saveFileLegacy(fileNameFull, content);
        }

        if (parentFolder == null) {
            return saveFileLegacy(fileNameFull, content);
        }

        try {
            getContentResolver().takePersistableUriPermission(parentFolder.getUri(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException e) {
            e.printStackTrace();
            return saveFileLegacy(fileName, content);
        }

        DocumentFile newFile = parentFolder.createFile("text/csv", fileName);
        if (newFile == null) {
            return false;
        }

        try (OutputStream os = getContentResolver().openOutputStream(newFile.getUri())) {
            if (os == null) {
                return false;
            }
            os.write(content.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    /**
     * Старый метод сохранения в папку Downloads (для совместимости).
     */
    private boolean saveFileLegacy(String fileName, String content) {
        ContentResolver resolver = getContentResolver();
        ContentValues contentValues = new ContentValues();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentValues.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            contentValues.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
            contentValues.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        } else {
            try {
                File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File file = new File(downloadsDir, fileName);
                if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
                    return false;
                }
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    fos.write(content.getBytes(StandardCharsets.UTF_8));
                    return true;
                }
            } catch (IOException e) {
                e.printStackTrace();
                return false;
            }
        }

        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues);
        if (uri == null) {
            return false;
        }

        try (OutputStream os = resolver.openOutputStream(uri)) {
            if (os == null) {
                return false;
            }
            os.write(content.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            resolver.delete(uri, null, null);
            e.printStackTrace();
            return false;
        }
    }

    private void openSettings() {
        Intent intent = new Intent(this, SettingsActivity.class);
        startActivity(intent);
    }

    private void updateUIFromSettings() {
        double weightCf = appSettings.getWeightCf();
        int distanceAdd = appSettings.getDistanceAdd();
        double weightLimit = appSettings.getWeightLimit();
        int diffThreshold = appSettings.getDiffThreshold();

        if (distanceAdd == 0) {
            if (!limitDataList.isEmpty()) {
                recalculateAllDataSamples();
            }
            // Показываем актуальную коррекцию в зависимости от режима
            String corrStr = getCorrectionInfoString();
            tvStatus.setText(String.format("⚙️ Коэф: %.2f, Корр: %s, Предел: %.1f, Порог: %d мм",
                    weightCf, corrStr, weightLimit, diffThreshold));
        } else {
            tvStatus.setText(String.format("⚙️ Коэф: %.2f, Корр: %d, Предел: %.1f, Порог: %d мм",
                    weightCf, distanceAdd, weightLimit, diffThreshold));
        }

        updateWakeLockState();
    }

    /**
     * Возвращает строку с описанием текущей коррекции для отображения в статусе.
     */
    private String getCorrectionInfoString() {
        int distanceAdd = appSettings.getDistanceAdd();
        if (distanceAdd != 0) {
            return String.valueOf(distanceAdd);
        }
        String mode = appSettings.getCorrectionMode();
        if (AppSettings.CORRECTION_MODE_GLOBAL.equals(mode)) {
            return "ДИН (" + globalDynamicDistanceAdd + ")";
        } else if (AppSettings.CORRECTION_MODE_PER_ROW.equals(mode)) {
            return "ДИН-РЯД (" + dynamicDistanceAddMap.toString() + ")";
        } else {
            // row_N
            int rowIdx = appSettings.getCorrectionModeRowIndex();
            if (rowIdx >= 0) {
                String letter = getColumnLetter(rowIdx);
                if (dynamicDistanceAddMap.containsKey(rowIdx)) {
                    return "ДИН-" + letter + " (" + dynamicDistanceAddMap.get(rowIdx) + ")";
                } else {
                    // fallback на глобальную
                    return "ДИН-" + letter + "→ГЛОБ (" + globalDynamicDistanceAdd + ")";
                }
            }
            return "ДИН (" + globalDynamicDistanceAdd + ")";
        }
    }

    /**
     * Возвращает эффективную коррекцию для указанной колонки (ряда)
     * в соответствии с текущим режимом коррекции.
     */
    private int getEffectiveCorrection(int col) {
        int distanceAdd = appSettings.getDistanceAdd();
        if (distanceAdd != 0) {
            return distanceAdd;
        }

        String mode = appSettings.getCorrectionMode();

        if (AppSettings.CORRECTION_MODE_GLOBAL.equals(mode)) {
            return globalDynamicDistanceAdd;
        } else if (AppSettings.CORRECTION_MODE_PER_ROW.equals(mode)) {
            return dynamicDistanceAddMap.getOrDefault(col, 0);
        } else if (mode != null && mode.startsWith(AppSettings.CORRECTION_MODE_ROW_PREFIX)) {
            int rowIdx = appSettings.getCorrectionModeRowIndex();
            if (rowIdx >= 0 && dynamicDistanceAddMap.containsKey(rowIdx)) {
                return dynamicDistanceAddMap.get(rowIdx);
            } else {
                // fallback на глобальную, если данных по ряду ещё нет
                return globalDynamicDistanceAdd;
            }
        }

        // fallback на всякий случай
        return globalDynamicDistanceAdd;
    }

    /**
     * Вычисляет глобальную динамическую коррекцию
     */
    private int calculateGlobalDynamicDistanceAdd() {
        if (limitDataList.isEmpty()) {
            return 0;
        }

        List<Double> diffs = new ArrayList<>();
        for (DataSample sample : limitDataList) {
            double diff = sample.getTargetWeight() - sample.getRawDistance();
            diffs.add(diff);
        }

        double median = calculateMedian(diffs);
        double mad = calculateMAD(diffs, median);
        if (mad < 0.001) {
            return (int) Math.round(median);
        }

        double weightedSum = 0.0;
        double weightSum = 0.0;
        double scale = 1.0;

        for (double diff : diffs) {
            double normalizedDiff = (diff - median) / (scale * mad);
            double weight = 1.0 / (1.0 + normalizedDiff * normalizedDiff);
            weightedSum += weight * diff;
            weightSum += weight;
        }

        double weightedAvg = weightSum > 0 ? weightedSum / weightSum : median;
        return (int) Math.round(weightedAvg);
    }

    /**
     * Пересчитывает все записи в limitDataList с текущей коррекцией
     */
    private void recalculateAllDataSamples() {
        for (DataSample sample : limitDataList) {
            int rawDist = sample.getRawDistance();
            int colCorrection = getEffectiveCorrection(sample.getCol());
            int correctedDistance = rawDist + colCorrection;
            sample.setDistance(correctedDistance);

            int targetWeight = sample.getTargetWeight();
            double diff = correctedDistance - targetWeight;
            sample.setDiff(diff);
        }

        updateLimitDataTable();
    }

    /**
     * Вычисляет динамическую коррекцию расстояния для каждого ряда (колонки) отдельно
     */
    private Map<Integer, Integer> calculateDynamicDistanceAddMap() {
        Map<Integer, List<Double>> diffsByCol = new HashMap<>();

        if (limitDataList.isEmpty()) {
            return new HashMap<>();
        }

        for (DataSample sample : limitDataList) {
            int col = sample.getCol();
            double diff = sample.getTargetWeight() - sample.getRawDistance();
            diffsByCol.computeIfAbsent(col, k -> new ArrayList<>()).add(diff);
        }

        Map<Integer, Integer> correctionMap = new HashMap<>();
        for (Map.Entry<Integer, List<Double>> entry : diffsByCol.entrySet()) {
            int col = entry.getKey();
            List<Double> diffs = entry.getValue();

            if (diffs.isEmpty()) {
                correctionMap.put(col, 0);
                continue;
            }

            double median = calculateMedian(diffs);
            double mad = calculateMAD(diffs, median);

            if (mad < 0.001) {
                correctionMap.put(col, (int) Math.round(median));
                continue;
            }

            double weightedSum = 0.0;
            double weightSum = 0.0;
            double scale = 1.0;

            for (double diff : diffs) {
                double normalizedDiff = (diff - median) / (scale * mad);
                double weight = 1.0 / (1.0 + normalizedDiff * normalizedDiff);
                weightedSum += weight * diff;
                weightSum += weight;
            }

            double weightedAvg = weightSum > 0 ? weightedSum / weightSum : median;
            correctionMap.put(col, (int) Math.round(weightedAvg));
        }

        return correctionMap;
    }

    private double calculateMedian(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int size = sorted.size();
        if (size % 2 == 1) {
            return sorted.get(size / 2);
        } else {
            return (sorted.get(size / 2 - 1) + sorted.get(size / 2)) / 2.0;
        }
    }

    private double calculateMAD(List<Double> values, double median) {
        double sumAbsDev = 0.0;
        for (double value : values) {
            sumAbsDev += Math.abs(value - median);
        }
        return sumAbsDev / values.size();
    }

    /**
     * Парсит значение ячейки CSV, чтобы получить номер стропы нижнего яруса
     */
    private int parseLowerTierNumber(String cellValue) {
        if (cellValue == null || cellValue.trim().isEmpty()) {
            return 0;
        }

        String trimmedValue = cellValue.trim();
        String[] parts = trimmedValue.split("/");
        if (parts.length == 2) {
            try {
                return Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * Получает целевое значение из текущей ячейки CSV
     */
    private Double getCurrentCsvValue() {
        DataManager dataManager = DataManager.getInstance();
        if (!dataManager.isCsvLoaded() || isTableDataExhausted) {
            return null;
        }

        MeasurementTarget target = getCurrentTarget();
        if (target == null) {
            return null;
        }

        String value = dataManager.getCellValue(target.row, target.col);
        if (value == null) {
            return null;
        }

        return dataManager.parseTargetWeightFromCell(value);
    }

    /**
     * Обновляет таблицу предельных данных.
     *
     * Если CSV не загружен, в колонке "Расч" показывается измеренное
     * расстояние (sample.getDistance()), а в колонке "Разн" — прочерк "—".
     */
    private void updateLimitDataTable() {
        tableLimitData.removeAllViews();

        String[] headers = {"Ном", "Расч", "Разн"};
        addTableRow(headers, true);

        if (limitDataList.isEmpty()) {
            String[] emptyRow = {"", "", ""};
            addTableRow(emptyRow, false);
            return;
        }

        DataManager dataManager = DataManager.getInstance();
        boolean hasCsvData = dataManager.isCsvLoaded();

        for (DataSample sample : limitDataList) {
            String fullIndex = sample.getFullIndex();

            String calculation;
            String diffValue;
            if (hasCsvData) {
                int measuredDistance = sample.getDistance();
                int requiredDistance = sample.getTargetWeight();
                calculation = String.format("%d - %d", measuredDistance, requiredDistance);
                diffValue = String.format("%.0f", sample.getDiff());
            } else {
                // Без CSV: показываем измеренное расстояние, разницу показать не с чем
                calculation = String.valueOf(sample.getDistance());
                diffValue = "—";
            }

            String[] rowData = new String[]{
                    fullIndex,
                    calculation,
                    diffValue
            };
            addTableRow(rowData, false);
        }

        limitDataScrollView.post(() -> {
            limitDataScrollView.fullScroll(View.FOCUS_DOWN);
        });
    }

    /**
     * Добавляет строку в таблицу
     */
    private void addTableRow(String[] columns, boolean isHeader) {
        TableRow tableRow = new TableRow(this);
        tableRow.setLayoutParams(new TableRow.LayoutParams(
                TableRow.LayoutParams.MATCH_PARENT,
                TableRow.LayoutParams.WRAP_CONTENT
        ));

        int diffThreshold = appSettings.getDiffThreshold();

        boolean highlightDiff = false;
        double diffValue = 0.0;
        if (!isHeader && columns.length == 3 && !columns[2].isEmpty()) {
            try {
                diffValue = Double.parseDouble(columns[2]);
                if (Math.abs(diffValue) > diffThreshold) {
                    highlightDiff = true;
                }
            } catch (NumberFormatException e) {
                // Игнорируем (например, прочерк "—")
            }
        }

        for (int i = 0; i < columns.length; i++) {
            TextView textView = new TextView(this);
            String column = columns[i] != null ? columns[i] : "";
            textView.setText(column);
            textView.setPadding(12, 8, 12, 8);
            textView.setMaxLines(1);
            textView.setEllipsize(android.text.TextUtils.TruncateAt.END);

            if (isHeader) {
                textView.setBackgroundColor(getResources().getColor(android.R.color.darker_gray));
                textView.setTextColor(getResources().getColor(android.R.color.white));
                textView.setTextSize(16);
                textView.setTypeface(null, android.graphics.Typeface.BOLD);
            } else {
                if (highlightDiff && i == 2) {
                    textView.setBackgroundColor(0xFFFFC0CB);
                } else {
                    int position = tableLimitData.getChildCount();
                    if (position % 2 == 1) {
                        textView.setBackgroundColor(0xFFF5F5F5);
                    } else {
                        textView.setBackgroundColor(0xFFFFFFFF);
                    }
                }
            }
            tableRow.addView(textView);
        }

        if (!isHeader) {
            View divider = new View(this);
            divider.setLayoutParams(new TableRow.LayoutParams(
                    TableRow.LayoutParams.MATCH_PARENT,
                    1
            ));
            divider.setBackgroundColor(0xFFE0E0E0);
            tableRow.addView(divider);
        }

        tableLimitData.addView(tableRow);
    }

    /**
     * Добавляет новую запись в список предельных данных
     */
    private void addLimitDataRecord(double correctedWeight, double targetWeight, int rawDistance, int distance, double diff, double weightLimit, int lowerTierNumber, String side, int col) {
        int weightOverLimit = (int) Math.round(correctedWeight - weightLimit);
        int targetWeightInt = (int) Math.round(targetWeight);

        soundManager.playRecordSound();

        DataSample sample = new DataSample(col, currentRowIndex,
                weightOverLimit, targetWeightInt, rawDistance, distance, diff, lowerTierNumber, side);
        limitDataList.add(sample);

        int settingsDistanceAdd = appSettings.getDistanceAdd();
        if (settingsDistanceAdd == 0) {
            // Авто-режим: всегда пересчитываем ОБЕ величины,
            // чтобы переключение режима в настройках работало без пересчёта
            globalDynamicDistanceAdd = calculateGlobalDynamicDistanceAdd();
            dynamicDistanceAddMap = calculateDynamicDistanceAddMap();
            recalculateAllDataSamples();

            double weightCf = appSettings.getWeightCf();
            tvStatus.setText(String.format("⚙️ Коэф: %.2f, Корр: %s, Предел: %.1f",
                    weightCf, getCorrectionInfoString(), weightLimit));
        } else {
            updateLimitDataTable();
        }
    }

    /**
     * Удаляет последнюю запись из списка предельных данных
     */
    private void clearLimitData() {
        if (limitDataList.isEmpty()) {
            weightOverLimitBuffer.clear();
            distanceBuffer.clear();
            dynamicDistanceAddMap.clear();
            globalDynamicDistanceAdd = 0;
            measurementQueue.clear();
            currentQueueIndex = 0;
            updateLimitDataTable();
            return;
        }

        DataSample lastSample = limitDataList.get(limitDataList.size() - 1);
        int removedCol = lastSample.getCol();
        int removedRow = lastSample.getRowIndex();
        String removedSide = lastSample.getSide();

        limitDataList.remove(limitDataList.size() - 1);

        weightOverLimitBuffer.clear();
        distanceBuffer.clear();

        int settingsDistanceAdd = appSettings.getDistanceAdd();
        if (settingsDistanceAdd == 0) {
            if (limitDataList.isEmpty()) {
                dynamicDistanceAddMap.clear();
                globalDynamicDistanceAdd = 0;
            } else {
                // Пересчитываем обе величины
                globalDynamicDistanceAdd = calculateGlobalDynamicDistanceAdd();
                dynamicDistanceAddMap = calculateDynamicDistanceAddMap();
                recalculateAllDataSamples();
            }
        }

        int targetQueueIndex = -1;
        for (int i = 0; i < measurementQueue.size(); i++) {
            MeasurementTarget target = measurementQueue.get(i);
            if (target.col == removedCol && target.row == removedRow &&
                    (target.side == null ? "" : target.side).equals(removedSide)) {
                targetQueueIndex = i;
                break;
            }
        }

        if (targetQueueIndex != -1) {
            currentQueueIndex = targetQueueIndex;
            MeasurementTarget currentTarget = getCurrentTarget();
            if (currentTarget != null) {
                currentColumnIndex = currentTarget.col;
                currentRowIndex = currentTarget.row;
                updateStatusForCurrentTarget();
            }
        } else {
            updateLimitDataTable();
        }

        isTableDataExhausted = false;
        updateLimitDataTable();
    }

    // ==================== МЕТОДЫ ДЛЯ РАБОТЫ С ОЧЕРЕДЬЮ ИЗМЕРЕНИЙ ====================

    private void buildMeasurementQueue() {
        measurementQueue.clear();
        currentQueueIndex = 0;

        DataManager dataManager = DataManager.getInstance();
        if (!dataManager.isCsvLoaded()) {
            return;
        }

        int columnCount = dataManager.getColumnCount();
        boolean isDualMode = appSettings.isDualMode();

        for (int col = 0; col < columnCount; col++) {
            int rowCount = dataManager.getRowCount(col);

            if (isDualMode) {
                for (int row = rowCount - 1; row >= 0; row--) {
                    String value = dataManager.getCellValue(row, col);
                    if (value != null && !value.trim().isEmpty()) {
                        measurementQueue.add(new MeasurementTarget(col, row, "l"));
                    }
                }
                for (int row = 0; row < rowCount; row++) {
                    String value = dataManager.getCellValue(row, col);
                    if (value != null && !value.trim().isEmpty()) {
                        measurementQueue.add(new MeasurementTarget(col, row, "r"));
                    }
                }
            } else {
                for (int row = 0; row < rowCount; row++) {
                    String value = dataManager.getCellValue(row, col);
                    if (value != null && !value.trim().isEmpty()) {
                        measurementQueue.add(new MeasurementTarget(col, row, ""));
                    }
                }
            }
        }

        syncCurrentIndexesWithQueue();
    }

    private void syncCurrentIndexesWithQueue() {
        MeasurementTarget firstTarget = getCurrentTarget();
        if (firstTarget != null) {
            currentColumnIndex = firstTarget.col;
            currentRowIndex = firstTarget.row;
        }
    }

    private MeasurementTarget getCurrentTarget() {
        if (measurementQueue.isEmpty() || currentQueueIndex >= measurementQueue.size()) {
            return null;
        }
        return measurementQueue.get(currentQueueIndex);
    }

    private void advanceToNextTarget() {
        currentQueueIndex++;
        MeasurementTarget next = getCurrentTarget();
        if (next != null) {
            currentColumnIndex = next.col;
            currentRowIndex = next.row;
            updateStatusForCurrentTarget();
            isTableDataExhausted = false;
        } else {
            isTableDataExhausted = true;
            tvStatus.setText("✅ Все данные из таблицы обработаны!");
        }
    }

    private void updateStatusForCurrentTarget() {
        MeasurementTarget target = getCurrentTarget();
        if (target == null) {
            tvStatus.setText("⏳ Ожидание данных...");
            return;
        }

        if (currentColumnIndex != target.col || currentRowIndex != target.row) {
            currentColumnIndex = target.col;
            currentRowIndex = target.row;
        }

        String colLetter = getColumnLetter(target.col);
        String rowNum = String.valueOf(target.row + 1);
        String sideDisplay = "";
        if (!target.side.isEmpty()) {
            sideDisplay = target.side.equals("l") ? " (левая)" : " (правая)";
        }

        String index = colLetter.toLowerCase() + rowNum + target.side;
        String statusMsg = String.format("⏳ %s%s - ожидание превышения ", index, sideDisplay);
        tvStatus.setText(statusMsg);
    }

    private boolean advanceToNextTableCell() {
        if (measurementQueue.isEmpty()) {
            isTableDataExhausted = true;
            return true;
        }

        advanceToNextTarget();

        if (isTableDataExhausted) {
            return true;
        }

        MeasurementTarget target = getCurrentTarget();
        while (target != null) {
            String value = DataManager.getInstance().getCellValue(target.row, target.col);
            if (value != null && !value.trim().isEmpty()) {
                currentColumnIndex = target.col;
                currentRowIndex = target.row;
                updateStatusForCurrentTarget();
                return false;
            }
            advanceToNextTarget();
            target = getCurrentTarget();
        }

        isTableDataExhausted = true;
        return true;
    }

    // ==================== МЕТОДЫ BLUETOOTH ====================

    private void checkPermissions() {
        String[] permissions;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions = new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION
            };
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            permissions = new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            };
        } else {
            return;
        }

        boolean allGranted = true;
        for (String permission : permissions) {
            if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
                allGranted = false;
                break;
            }
        }

        if (!allGranted) {
            ActivityCompat.requestPermissions(this, permissions, REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            boolean allGranted = true;
            for (int result : grantResults) {
                if (result != PackageManager.PERMISSION_GRANTED) {
                    allGranted = false;
                    break;
                }
            }
            if (allGranted) {
                Toast.makeText(this, "Разрешения получены", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Для работы приложения нужны разрешения", Toast.LENGTH_LONG).show();
                tvStatus.setText("❌ Нет разрешений");
            }
        }
    }

    private boolean isLocationEnabled() {
        LocationManager locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (locationManager == null) {
            return false;
        }
        try {
            return locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) {
            return false;
        }
    }

    private void showLocationDisabledDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("Включите геолокацию")
                .setMessage("Для поиска BLE-устройств необходимо включить геолокацию на устройстве. " +
                        "Это требование системы Android. Перейти в настройки?")
                .setPositiveButton("Настройки", (dialog, which) -> {
                    Intent intent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
                    startActivity(intent);
                })
                .setNegativeButton("Отмена", (dialog, which) -> {
                    tvStatus.setText("❌ Сканирование невозможно: геолокация выключена");
                })
                .show();
    }

    private void startScan() {
        if (bleScanner == null) {
            Toast.makeText(this, "BLE не поддерживается", Toast.LENGTH_SHORT).show();
            return;
        }

        if (!bluetoothAdapter.isEnabled()) {
            tvStatus.setText("⚠️ Включите Bluetooth");
            Toast.makeText(this, "Пожалуйста, включите Bluetooth", Toast.LENGTH_LONG).show();
            return;
        }

        if (!isLocationEnabled()) {
            showLocationDisabledDialog();
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                tvStatus.setText("❌ Нет разрешения BLUETOOTH_SCAN");
                return;
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            tvStatus.setText("❌ Нет разрешения ACCESS_FINE_LOCATION");
            return;
        }

        if (isScanning) {
            return;
        }

        isScanning = true;
        btnScan.setText("⏹️");
        btnScan.setEnabled(true);

        try {
            bleScanner.startScan(scanCallback);
        } catch (Exception e) {
            e.printStackTrace();
            isScanning = false;
            btnScan.setText("🔍");
            tvStatus.setText("❌ Ошибка запуска сканирования");
            return;
        }

        handler.postDelayed(() -> {
            if (isScanning) {
                stopScan();
                if (!isConnected) {
                    tvStatus.setText("⏹️ Устройство не найдено. Нажмите 🔍 для повторного поиска.");
                } else {
                    tvStatus.setText("⏹️ Сканирование остановлено (таймаут)");
                }
                Toast.makeText(MainActivity.this, "Сканирование завершено", Toast.LENGTH_SHORT).show();
            }
        }, 15000);
    }

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (bleScanner != null && isScanning) {
            try {
                bleScanner.stopScan(scanCallback);
            } catch (Exception e) {
                e.printStackTrace();
            }
            isScanning = false;
            if (!isConnected) {
                btnScan.setText("🔍");
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void autoConnectToDevice(BluetoothDevice device) {
        if (device == null) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                tvStatus.setText("❌ Нет разрешения BLUETOOTH_CONNECT");
                return;
            }
        }

        currentDevice = device;
        tvStatus.setText("🔗 Автоподключение к " + device.getName() + "...");
        bluetoothGatt = device.connectGatt(this, false, gattCallback);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            @SuppressLint("MissingPermission") String deviceName = device.getName();

            if (deviceName != null && !deviceName.isEmpty()) {
                runOnUiThread(() -> {
                    tvStatus.setText("📱 Найдено: " + deviceName + "\nMAC: " + device.getAddress());
                });
            }

            if (deviceName != null && deviceName.equals("Measuring PSS")) {
                runOnUiThread(() -> {
                    tvStatus.setText("✅ Найдено устройство: " + deviceName + "\nMAC: " + device.getAddress());
                    Toast.makeText(MainActivity.this, "Найдено: " + deviceName + ", подключение...", Toast.LENGTH_SHORT).show();
                });

                stopScan();
                autoConnectToDevice(device);
            }
        }

        @Override
        public void onBatchScanResults(java.util.List<ScanResult> results) {
            for (ScanResult result : results) {
                BluetoothDevice device = result.getDevice();
                @SuppressLint("MissingPermission") String deviceName = device.getName();
                if (deviceName != null && deviceName.equals("Measuring PSS")) {
                    runOnUiThread(() -> {
                        tvStatus.setText("✅ Найдено: " + deviceName + "\nMAC: " + device.getAddress());
                        Toast.makeText(MainActivity.this, "Найдено: " + deviceName + ", подключение...", Toast.LENGTH_SHORT).show();
                    });

                    stopScan();
                    autoConnectToDevice(device);
                    break;
                }
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            runOnUiThread(() -> {
                isScanning = false;
                btnScan.setText("🔍");
                String errorMsg;
                switch (errorCode) {
                    case SCAN_FAILED_ALREADY_STARTED:
                        errorMsg = "Сканирование уже запущено";
                        break;
                    case SCAN_FAILED_APPLICATION_REGISTRATION_FAILED:
                        errorMsg = "Ошибка регистрации приложения";
                        break;
                    case SCAN_FAILED_INTERNAL_ERROR:
                        errorMsg = "Внутренняя ошибка";
                        break;
                    case SCAN_FAILED_FEATURE_UNSUPPORTED:
                        errorMsg = "Функция не поддерживается";
                        break;
                    default:
                        errorMsg = "Ошибка: " + errorCode;
                }
                tvStatus.setText("❌ Ошибка сканирования: " + errorMsg);
                Toast.makeText(MainActivity.this, "Ошибка сканирования: " + errorMsg, Toast.LENGTH_LONG).show();
            });
        }
    };

    private void disconnectDevice() {
        if (bluetoothGatt != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                    bluetoothGatt.disconnect();
                    bluetoothGatt.close();
                }
            } else {
                bluetoothGatt.disconnect();
                bluetoothGatt.close();
            }
            bluetoothGatt = null;
        }
        isConnected = false;
        updateUI(false);
        tvStatus.setText("❌ Отключено");
        jsonBuffer.setLength(0);
        resetTableState();
    }

    private void resetTableState() {
        currentRowIndex = 0;
        currentColumnIndex = 0;
        isTableDataExhausted = false;
        weightOverLimitBuffer.clear();
        distanceBuffer.clear();
        rawDistanceWindow.clear();
        dynamicDistanceAddMap.clear();
        globalDynamicDistanceAdd = 0;
        measurementQueue.clear();
        currentQueueIndex = 0;
    }

    // ==================== GATT CALLBACK ====================

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                isConnected = true;

                jsonBuffer.setLength(0);
                Log.d(TAG, "onConnectionStateChange: CONNECTED, status=" + status);
                runOnUiThread(() -> {
                    tvStatus.setText("✅ Подключено к " + currentDevice.getName());

                    // Сохраняем MAC подключённого устройства для экрана настроек
                    if (currentDevice != null) {
                        appSettings.setLastConnectedMac(currentDevice.getAddress());
                    }

                    updateUI(true);
                    appState.setState(AppState.State.EXPECT_DATA);
                    updateStatusForCurrentTarget();
                    resetTableState();
                    buildMeasurementQueue();
                    if (!measurementQueue.isEmpty()) {
                        updateStatusForCurrentTarget();
                    } else {
                        DataManager dataManager = DataManager.getInstance();
                        if (dataManager.isCsvLoaded()) {
                            tvStatus.setText("⚠️ Нет данных для измерений. Загрузите CSV.");
                        } else {
                            // Без CSV работаем по методике замера, начиная со стропы a1
                            currentColumnIndex = 0;
                            currentRowIndex = 0;
                            updateStatusWithoutCsv();
                        }
                    }
                });

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                        return;
                    }
                }
                gatt.discoverServices();
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                isConnected = false;
                jsonBuffer.setLength(0);
                Log.d(TAG, "onConnectionStateChange: DISCONNECTED, status=" + status);
                runOnUiThread(() -> {
                    tvStatus.setText("❌ Отключено");
                    updateUI(false);
                    resetTableState();
                });
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            Log.d(TAG, "onServicesDiscovered: status=" + status);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "onServicesDiscovered failed, status=" + status);
                return;
            }

            BluetoothGattService service = gatt.getService(SERVICE_UUID);
            if (service == null) {
                Log.e(TAG, "SERVICE_UUID не найден!");
                runOnUiThread(() -> tvStatus.setText("❌ Сервис не найден"));
                return;
            }

            BluetoothGattCharacteristic characteristic = service.getCharacteristic(NOTIFY_UUID);
            if (characteristic == null) {
                Log.e(TAG, "NOTIFY_UUID не найден!");
                runOnUiThread(() -> tvStatus.setText("❌ Характеристика уведомлений не найдена"));
                return;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    return;
                }
            }

            // Локальное включение уведомлений — не занимает очередь GATT
            boolean okLocal = gatt.setCharacteristicNotification(characteristic, true);
            Log.d(TAG, "setCharacteristicNotification = " + okLocal);

            // Запускаем цепочку: MTU -> CCCD -> чтение калибровки.
            // CCCD пишем ТОЛЬКО в onMtuChanged — не здесь, иначе очередь занята
            boolean mtuRequested = gatt.requestMtu(200);
            Log.d(TAG, "requestMtu = " + mtuRequested);

            if (!mtuRequested) {
                // Редкий случай: MTU не принят (например, уже согласован).
                // Продолжаем без него — сразу пишем CCCD
                writeCccdAndThenReadCalibration(gatt);
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            Log.d(TAG, "onDescriptorWrite: uuid=" + descriptor.getUuid() + ", status=" + status);
            if (!descriptor.getUuid().equals(CCCD_UUID)) {
                return;
            }

            runOnUiThread(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    tvStatus.setText("✅ Подписка на уведомления активирована");
                } else {
                    tvStatus.setText("❌ Ошибка подписки CCCD: " + status);
                }
            });

            // Notify гарантированно включены — теперь очередь свободна,
            // читаем таблицу калибровки
            if (status == BluetoothGatt.GATT_SUCCESS) {
                readCalibrationFromDevice(gatt);
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            Log.d(TAG, "onMtuChanged: mtu=" + mtu + ", status=" + status);
            // Очередь свободна — следующий шаг цепочки: запись CCCD
            writeCccdAndThenReadCalibration(gatt);
        }

        /**
         * Записывает CCCD (включение notify на стороне ESP32).
         * Чтение калибровки запускается из onDescriptorWrite — после успеха.
         */
        private void writeCccdAndThenReadCalibration(BluetoothGatt gatt) {
            BluetoothGattService service = gatt.getService(SERVICE_UUID);
            if (service == null) {
                return;
            }
            BluetoothGattCharacteristic characteristic = service.getCharacteristic(NOTIFY_UUID);
            if (characteristic == null) {
                return;
            }

            BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD_UUID);
            if (descriptor == null) {
                Log.e(TAG, "CCCD дескриптор не найден!");
                runOnUiThread(() -> tvStatus.setText("❌ CCCD не найден"));
                return;
            }

            boolean okWrite;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int result = gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                okWrite = (result == BluetoothStatusCodes.SUCCESS);
            } else {
                descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                okWrite = gatt.writeDescriptor(descriptor);
            }
            Log.d(TAG, "writeDescriptor = " + okWrite);

            if (!okWrite) {
                // Очередь не приняла операцию — одна отложенная попытка
                Log.w(TAG, "writeDescriptor вернул false, повтор через 300 мс");
                handler.postDelayed(() -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    } else {
                        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        gatt.writeDescriptor(descriptor);
                    }
                }, 300);
            }
        }

        private void readCalibrationFromDevice(BluetoothGatt gatt) {
            if (gatt == null) {
                return;
            }
            BluetoothGattService service = gatt.getService(SERVICE_UUID);
            if (service == null) {
                return;
            }
            BluetoothGattCharacteristic calibChar = service.getCharacteristic(CALIB_UUID);
            if (calibChar == null) {
                Log.d(TAG, "Характеристика калибровки не найдена — используется прежняя калибровка");
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    return;
                }
            }
            boolean ok = gatt.readCharacteristic(calibChar);
            Log.d(TAG, "readCharacteristic(CALIB) = " + ok);
        }

        // Новый API для Android 13+
        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            if (characteristic.getUuid().equals(CALIB_UUID)) {
                applyEsp32Calibration(value, status);
            }
        }

        // Старый API для Android < 13
        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return; // уже обработано новым API
            }
            if (characteristic.getUuid().equals(CALIB_UUID)) {
                applyEsp32Calibration(characteristic.getValue(), status);
            }
        }

        private void applyEsp32Calibration(byte[] value, int status) {

            if (appSettings != null && !appSettings.getCalibrationUri().isEmpty()) {
                Log.d(TAG, "В настройках выбран файл калибровки — таблица ESP32 пропущена");
                return;
            }

            if (status != BluetoothGatt.GATT_SUCCESS || value == null || value.length == 0) {
                Log.w(TAG, "Калибровка от ESP32 не получена — остаётся прежняя");
                return;
            }
            String tableText = new String(value, StandardCharsets.UTF_8).trim();
            final boolean loaded = DistanceCalibration.getInstance().loadFromString(tableText, "ESP32");
            runOnUiThread(() -> {
                if (loaded) {
                    tvStatus.setText("✅ Калибровка получена от ESP32");
                    Log.d(TAG, "Калибровка ESP32: "
                            + DistanceCalibration.getInstance().getStatusSummary());
                } else {
                    Log.w(TAG, "Таблица ESP32 не разобрана — остаётся прежняя калибровка");
                }
            });
        }

        // ИСПРАВЛЕНО: новый API для Android 13+
        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            if (characteristic.getUuid().equals(NOTIFY_UUID)) {
                handleIncomingData(value);
            }
        }

        // Старый API для Android < 13
        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return; // уже обработано новым API
            }
            if (characteristic.getUuid().equals(NOTIFY_UUID)) {
                handleIncomingData(characteristic.getValue());
            }
        }

        private void handleIncomingData(byte[] data) {
            if (data == null) return;
            String receivedData = new String(data);
            Log.d(TAG, "onCharacteristicChanged: " + receivedData);

            runOnUiThread(() -> {
                jsonBuffer.append(receivedData);
                processJsonBuffer();
            });
        }

        /**
         * Добавляет сырое расстояние в скользящее окно девиации и
         * выкидывает записи старше 10 секунд. Вызывается на каждый входящий пакет.
         */
        private void addRawDistanceSample(int rawDistance) {
            long now = System.currentTimeMillis();
            rawDistanceWindow.add(new long[]{now, rawDistance});
            long cutoff = now - DEVIATION_WINDOW_MS;
            while (!rawDistanceWindow.isEmpty() && rawDistanceWindow.get(0)[0] < cutoff) {
                rawDistanceWindow.remove(0);
            }
        }

        /**
         * Взвешенное среднее сырого расстояния за окно. Вес каждой записи —
         * exp(-возраст / TAU): чем свежее замер, тем он весомее.
         * Устаревшие записи отфильтровываются прямо здесь, поэтому метод
         * корректен и без новых пакетов.
         */
        private double getWeightedAverageRawDistance() {
            long now = System.currentTimeMillis();
            long cutoff = now - DEVIATION_WINDOW_MS;
            double weightedSum = 0.0;
            double weightSum = 0.0;
            for (long[] entry : rawDistanceWindow) {
                if (entry[0] < cutoff) {
                    continue;
                }
                double age = now - entry[0];
                double w = Math.exp(-age / DEVIATION_WEIGHT_TAU_MS);
                weightedSum += w * entry[1];
                weightSum += w;
            }
            return weightSum > 0 ? weightedSum / weightSum : 0.0;
        }

        /**
         * Полный размах (max - min) сырого расстояния за окно, в мм.
         */
        private int getRawDistanceSpread() {
            long now = System.currentTimeMillis();
            long cutoff = now - DEVIATION_WINDOW_MS;
            int min = Integer.MAX_VALUE;
            int max = Integer.MIN_VALUE;
            boolean hasData = false;
            for (long[] entry : rawDistanceWindow) {
                if (entry[0] < cutoff) {
                    continue;
                }
                hasData = true;
                int d = (int) entry[1];
                if (d < min) min = d;
                if (d > max) max = d;
            }
            return hasData ? (max - min) : 0;
        }

        /**
         * Основная строка веса и расстояния — как раньше, без девиации.
         */
        private String buildWeightDistanceText(double correctedWeight, int correctedDistance) {
            return String.format("⚖️: %.1f кг, 📏: %d мм",
                    correctedWeight / 1000.0, correctedDistance);
        }

        /**
         * Строка девиации за последние 10 секунд: средн. — взвешенное по свежести
         * среднее сырого (до калибровки) расстояния, размах — max-min за окно.
         */
        private String buildDeviationText() {
            if (rawDistanceWindow.isEmpty()) {
                return "";
            }
            double avg = getWeightedAverageRawDistance();
            int spread = getRawDistanceSpread();
            return String.format("за 10 с: средн. %.0f мм, размах %d мм", avg, spread);
        }

        private void processJsonBuffer() {
            String buffer = jsonBuffer.toString();

            if (buffer.isEmpty()) {
                return;
            }

            int startIndex = buffer.indexOf("{");
            int endIndex = -1;
            String validJson = null;

            while (startIndex != -1) {
                endIndex = findMatchingBrace(buffer, startIndex);

                if (endIndex == -1) {
                    break;
                }

                String potentialJson = buffer.substring(startIndex, endIndex + 1);

                try {
                    gson.fromJson(potentialJson, DataModel.class);
                    validJson = potentialJson;
                    break;
                } catch (Exception e) {
                    startIndex = buffer.indexOf("{", startIndex + 1);
                }
            }

            if (validJson == null) {
                if (buffer.length() > 1000) {
                    jsonBuffer.setLength(0);
                }
                return;
            }

            int processedEnd = buffer.indexOf(validJson) + validJson.length();
            jsonBuffer.delete(0, processedEnd);


            try {
                DataModel dataModel = gson.fromJson(validJson, DataModel.class);

                double weightCf = appSettings.getWeightCf();
                double weightLimit = appSettings.getWeightLimit();

                double correctedWeight = dataModel.getWeight() * weightCf;
                int rawDistance = dataModel.getDistance();

                // ДЕВИАЦИЯ: сыпем сырое (до калибровки) значение в скользящее окно
                addRawDistanceSample(rawDistance);

                // НОВОЕ: калибровка дальномера по таблице — в самом начале конвейера,
                // до distance_add и динамической (MAD) коррекции
                rawDistance = DistanceCalibration.getInstance().correct(rawDistance);

                // Используем эффективную коррекцию в зависимости от режима и текущего ряда
                int effectiveCorrection = getEffectiveCorrection(currentColumnIndex);
                int correctedDistance = rawDistance + effectiveCorrection;

                // ИЗМЕНЕНО: вывод веса в кг с одним знаком после запятой
                tvWeightDistance.setText(buildWeightDistanceText(correctedWeight, correctedDistance));
                tvDeviation.setText(buildDeviationText());

                if (appState.getCurrentState() == AppState.State.EXPECT_DATA) {
                    if (correctedWeight > weightLimit && !appState.isDataRecordedForCycle()) {
                        DataManager dataManager = DataManager.getInstance();
                        double overWeight = correctedWeight - weightLimit;

                        if (overWeight < 1000) {
                            appState.setOverWeightWarningShown(false);
                            if (dataManager.isCsvLoaded()) {
                                processWithCsvData(correctedWeight, correctedDistance, rawDistance, dataModel, weightLimit);
                            } else {
                                // Без CSV тоже работаем по методике замера
                                processWithoutCsvData(correctedWeight, correctedDistance, rawDistance, dataModel, weightLimit);
                            }
                        } else {
                            if (!appState.isOverWeightWarningShown()) {
                                Toast.makeText(MainActivity.this, "Слишком большое превышение веса!", Toast.LENGTH_SHORT).show();
                                appState.setOverWeightWarningShown(true);
                            }
                        }
                    } else if (correctedWeight <= weightLimit) {
                        appState.setOverWeightWarningShown(false);
                    }
                } else if (appState.getCurrentState() == AppState.State.EXPECT_RETURN) {
                    double returnThreshold = weightLimit * 0.9;
                    if (correctedWeight < returnThreshold) {
                        appState.setState(AppState.State.EXPECT_DATA);
                        DataManager dataManager = DataManager.getInstance();
                        if (dataManager.isCsvLoaded()) {
                            updateStatusForCurrentTarget();
                        } else {
                            updateStatusWithoutCsv();
                        }
                    }
                }

            } catch (Exception e) {
                tvWeightDistance.setText("⚠️ Ошибка парсинга: " + e.getMessage());
                e.printStackTrace();
                if (jsonBuffer.length() > 0) {
                    processJsonBuffer();
                }
            }
        }

        private int findMatchingBrace(String buffer, int start) {
            int depth = 0;
            for (int i = start; i < buffer.length(); i++) {
                char c = buffer.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
            return -1;
        }

        /**
         * Обработка данных с использованием CSV таблицы.
         * Методика замера (вместо количества замеров) + взвешенное усреднение.
         */
        private void processWithCsvData(double correctedWeight, int correctedDistance, int rawDistance, DataModel dataModel, double weightLimit) {
            DataManager dataManager = DataManager.getInstance();

            if (isTableDataExhausted) {
                tvStatus.setText("❌ Данные из таблицы закончились!");
                return;
            }

            if (measurementQueue.isEmpty()) {
                buildMeasurementQueue();
                if (measurementQueue.isEmpty()) {
                    tvStatus.setText("❌ Нет данных для измерений. Загрузите CSV.");
                    return;
                }
            }

            MeasurementTarget target = getCurrentTarget();
            if (target == null) {
                advanceToNextTarget();
                target = getCurrentTarget();
                if (target == null) {
                    tvStatus.setText("❌ Нет текущей цели измерения!");
                    return;
                }
            }

            if (currentColumnIndex != target.col || currentRowIndex != target.row) {
                currentColumnIndex = target.col;
                currentRowIndex = target.row;
            }

            String rawCellValue = dataManager.getCellValue(target.row, target.col);
            Double csvValue = dataManager.parseTargetWeightFromCell(rawCellValue);
            int lowerTierNumber = parseLowerTierNumber(rawCellValue);

            if (csvValue == null) {
                String columnLetter = getColumnLetter(target.col);
                String message = String.format("⚠️ Ячейка %s%d не содержит число или пуста",
                        columnLetter, target.row + 1);
                tvStatus.setText(message);
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();

                advanceToNextTableCell();
                if (isTableDataExhausted) {
                    tvStatus.setText("❌ Данные из таблицы закончились!");
                }
                return;
            }

            double diff = correctedDistance - csvValue;
            lastCsvValue = csvValue;

            double weightOverLimit = correctedWeight - weightLimit;
            weightOverLimitBuffer.add(weightOverLimit);
            distanceBuffer.add(correctedDistance);

            int methodCount = appSettings.getMeasurementCountForMethod();
            double[] weights = appSettings.getWeightsForMethod();

            if (weightOverLimitBuffer.size() >= methodCount) {
                double avgWeightOverLimit = 0.0;
                double avgDistance = 0.0;
                for (int i = 0; i < methodCount; i++) {
                    double w = weights[i];
                    avgWeightOverLimit += w * weightOverLimitBuffer.get(i);
                    avgDistance += w * distanceBuffer.get(i);
                }

                double avgDiff = avgDistance - lastCsvValue;

                String side = target.side;

                soundManager.playRecordSound();

                addLimitDataRecord(
                        correctedWeight,
                        lastCsvValue,
                        rawDistance,
                        (int) Math.round(avgDistance),
                        avgDiff,
                        weightLimit,
                        lowerTierNumber,
                        side,
                        target.col
                );

                String colLetter = getColumnLetter(target.col);
                String index = colLetter.toLowerCase() + (target.row + 1) + side;

                String statusMsg = String.format("✅ Записано (%s): %s, Diff: %.2f",
                        getMeasurementMethodShortName(), index, avgDiff);
                tvStatus.setText(statusMsg);

                weightOverLimitBuffer.clear();
                distanceBuffer.clear();

                advanceToNextTableCell();
                if (isTableDataExhausted) {
                    tvStatus.setText("✅ Все данные из таблицы обработаны!");
                }
            } else {
                MeasurementTarget currentTarget = getCurrentTarget();
                if (currentTarget != null) {
                    String colLetter = getColumnLetter(currentTarget.col);
                    String index = colLetter.toLowerCase() + (currentTarget.row + 1) + currentTarget.side;

                    String statusMsg = String.format("⏳ Замер %d из %d для стропы %s",
                            weightOverLimitBuffer.size(), methodCount, index);
                    tvStatus.setText(statusMsg);
                }

                soundManager.playClickSound();
            }

            dataModel.setRecorded(true);
            appState.setDataRecordedForCycle(true);
            appState.setState(AppState.State.EXPECT_RETURN);
        }

        /**
         * Обработка данных БЕЗ CSV по методике замера.
         * Накапливает N натяжений, взвешенно усредняет, пишет в таблицу.
         * После финальной записи инкрементирует currentRowIndex (a1 → a2 → a3 → …).
         * side игнорируется (всегда ""), lowerTierNumber = 0, targetWeight = 0, diff = 0.
         */
        private void processWithoutCsvData(double correctedWeight, int correctedDistance, int rawDistance, DataModel dataModel, double weightLimit) {
            double weightOverLimit = correctedWeight - weightLimit;
            weightOverLimitBuffer.add(weightOverLimit);
            distanceBuffer.add(correctedDistance);

            int methodCount = appSettings.getMeasurementCountForMethod();
            double[] weights = appSettings.getWeightsForMethod();

            String colLetter = getColumnLetter(currentColumnIndex);
            String index = colLetter.toLowerCase() + (currentRowIndex + 1);

            if (weightOverLimitBuffer.size() >= methodCount) {
                // Взвешенное усреднение по методике (сумма весов = 1.0)
                double avgWeightOverLimit = 0.0;
                double avgDistance = 0.0;
                for (int i = 0; i < methodCount; i++) {
                    double w = weights[i];
                    avgWeightOverLimit += w * weightOverLimitBuffer.get(i);
                    avgDistance += w * distanceBuffer.get(i);
                }

                soundManager.playRecordSound();

                addLimitDataRecord(
                        correctedWeight,
                        0.0,                     // targetWeight — нет CSV
                        rawDistance,
                        (int) Math.round(avgDistance),
                        0.0,                     // diff — нет CSV, сравнивать не с чем
                        weightLimit,
                        0,                       // lowerTierNumber — нет CSV
                        "",                      // side — без CSV игнорируется
                        currentColumnIndex
                );

                String statusMsg = String.format("✅ Записано (%s): %s, Dist: %d",
                        getMeasurementMethodShortName(), index, (int) Math.round(avgDistance));
                tvStatus.setText(statusMsg);

                weightOverLimitBuffer.clear();
                distanceBuffer.clear();

                // Без CSV переходим к следующей стропе: a1 → a2 → a3 → …
                currentRowIndex++;

                updateStatusWithoutCsv();
            } else {
                String statusMsg = String.format("⏳ Замер %d из %d для стропы %s",
                        weightOverLimitBuffer.size(), methodCount, index);
                tvStatus.setText(statusMsg);

                soundManager.playClickSound();
            }

            dataModel.setRecorded(true);
            appState.setDataRecordedForCycle(true);
            appState.setState(AppState.State.EXPECT_RETURN);
        }
    };

    /**
     * Обновляет статус для режима без CSV: показывает текущую стропу
     * и прогресс по методике (если буфер уже частично накоплен).
     */
    private void updateStatusWithoutCsv() {
        String colLetter = getColumnLetter(currentColumnIndex);
        String index = colLetter.toLowerCase() + (currentRowIndex + 1);
        int methodCount = appSettings.getMeasurementCountForMethod();
        int current = weightOverLimitBuffer.size();

        if (current > 0 && current < methodCount) {
            tvStatus.setText(String.format("⏳ Замер %d из %d для стропы %s (ожидание превышения)",
                    current, methodCount, index));
        } else {
            tvStatus.setText(String.format("⏳ %s - ожидание превышения (без CSV, %s)",
                    index, getMeasurementMethodShortName()));
        }
    }

    /**
     * Короткое имя текущей методики для сообщений в статусе.
     */
    private String getMeasurementMethodShortName() {
        String method = appSettings.getMeasurementMethod();
        if (AppSettings.MEASUREMENT_METHOD_1.equals(method)) {
            return "1 замер";
        } else if (AppSettings.MEASUREMENT_METHOD_2.equals(method)) {
            return "2 замера, среднее";
        } else if (AppSettings.MEASUREMENT_METHOD_3.equals(method)) {
            return "3 замера, среднее";
        } else if (AppSettings.MEASUREMENT_METHOD_4.equals(method)) {
            return "2 замера, 0.1 / 0.9";
        } else if (AppSettings.MEASUREMENT_METHOD_5.equals(method)) {
            return "3 замера, квадрат";
        } else if (AppSettings.MEASUREMENT_METHOD_6.equals(method)) {
            return "5 замеров, квадрат";
        }
        return "1 замер";
    }

    private String getColumnLetter(int index) {
        StringBuilder sb = new StringBuilder();
        index++;

        while (index > 0) {
            index--;
            char letter = (char) ('A' + (index % 26));
            sb.insert(0, letter);
            index = index / 26;
        }

        return sb.toString();
    }

    private void updateUI(boolean connected) {
        btnScan.setEnabled(!connected);

        if (!connected && !isScanning) {
            btnScan.setText("🔍");
        } else if (!connected && isScanning) {
            btnScan.setText("⏹️");
        }

        if (!connected) {
            tvWeightDistance.setText("⚖️: --, 📏: --");
            tvDeviation.setText("");
        }
    }

    private void manualStartScan() {
        if (isConnected) {
            Toast.makeText(this, "Уже подключено к устройству", Toast.LENGTH_SHORT).show();
            return;
        }
        startScan();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releaseWakeLock();
        if (soundManager != null) {
            soundManager.release();
        }
        stopScan();
        disconnectDevice();
    }

    private void refreshMeasurementQueue() {
        DataManager dataManager = DataManager.getInstance();
        if (!dataManager.isCsvLoaded()) {
            tvStatus.setText("⚠️ CSV не загружен. Загрузите файл.");
            return;
        }

        measurementQueue.clear();
        currentQueueIndex = 0;
        buildMeasurementQueue();

        if (!measurementQueue.isEmpty()) {
            tvStatus.setText("🔄 Очередь обновлена. Всего целей: " + measurementQueue.size());
            updateStatusForCurrentTarget();
        } else {
            tvStatus.setText("⚠️ Нет данных для измерений.");
        }
    }
}