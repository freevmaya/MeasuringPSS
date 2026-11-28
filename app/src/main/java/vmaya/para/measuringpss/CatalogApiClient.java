// app/src/main/java/vmaya/para/measuringpss/CatalogApiClient.java
package vmaya.para.measuringpss;

import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Клиент для API каталога.
 * Все методы блокирующие — вызывать из фонового потока.
 */
public class CatalogApiClient {

    private static final String TAG = "CatalogApiClient";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 20000;

    private final Gson gson = new Gson();

    // ==================== HTTP ====================

    private String httpGet(String url) throws IOException {
        HttpURLConnection connection = null;
        try {
            Log.d(TAG, "GET " + url);
            URL u = new URL(url);
            connection = (HttpURLConnection) u.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setInstanceFollowRedirects(true);

            int code = connection.getResponseCode();
            Log.d(TAG, "HTTP " + code + " for " + url);

            InputStream stream = (code >= 200 && code < 300)
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            if (stream == null) {
                throw new IOException("HTTP " + code + " (пустой поток)");
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            String body = sb.toString();
            Log.d(TAG, "RESPONSE (" + body.length() + " chars): "
                    + (body.length() > 500 ? body.substring(0, 500) + "…" : body));
            return body;
        } catch (IOException e) {
            Log.e(TAG, "IOException for " + url + ": " + e.getMessage(), e);
            throw e;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    // ==================== API методы ====================

    public List<CatalogModels.Manufacturer> fetchManufacturers(String baseUrl) throws IOException {
        String url = baseUrl + "/api/manufacturers";
        String body = httpGet(url);
        CatalogModels.ManufacturersResponse response;
        try {
            response = gson.fromJson(body, CatalogModels.ManufacturersResponse.class);
        } catch (JsonSyntaxException e) {
            Log.e(TAG, "JSON parse error (manufacturers): " + e.getMessage());
            throw new IOException("Некорректный JSON", e);
        }
        if (response == null) {
            throw new IOException("Пустой ответ (manufacturers)");
        }
        if (!response.success) {
            String err = response.error != null ? response.error : "success=false";
            Log.e(TAG, "API error (manufacturers): " + err);
            throw new IOException(err);
        }
        List<CatalogModels.Manufacturer> data = response.data != null ? response.data : new ArrayList<>();
        Log.d(TAG, "manufacturers: " + data.size());
        return data;
    }

    public List<CatalogModels.Wing> fetchWings(String baseUrl, int manufacturerId) throws IOException {
        String url = baseUrl + "/api/manufacturers/" + manufacturerId + "/wings";
        String body = httpGet(url);
        CatalogModels.WingsResponse response;
        try {
            response = gson.fromJson(body, CatalogModels.WingsResponse.class);
        } catch (JsonSyntaxException e) {
            Log.e(TAG, "JSON parse error (wings): " + e.getMessage());
            throw new IOException("Некорректный JSON", e);
        }
        if (response == null) {
            throw new IOException("Пустой ответ (wings)");
        }
        if (!response.success) {
            String err = response.error != null ? response.error : "success=false";
            Log.e(TAG, "API error (wings): " + err);
            throw new IOException(err);
        }
        List<CatalogModels.Wing> all = new ArrayList<>();
        if (response.data != null && response.data.wings != null) {
            all.addAll(response.data.wings);
        }
        Log.d(TAG, "wings raw: " + all.size());
        List<CatalogModels.Wing> result = new ArrayList<>();
        for (CatalogModels.Wing w : all) {
            if (w != null && w.catalog_match) {
                result.add(w);
            }
        }
        Log.d(TAG, "wings with catalog_match=true: " + result.size());
        return result;
    }

    public CatalogModels.LinesData fetchLines(String baseUrl, int wingId) throws IOException {
        String url = baseUrl + "/api/wings/" + wingId + "/lines";
        String body = httpGet(url);
        CatalogModels.LinesResponse response;
        try {
            response = gson.fromJson(body, CatalogModels.LinesResponse.class);
        } catch (JsonSyntaxException e) {
            Log.e(TAG, "JSON parse error (lines): " + e.getMessage());
            throw new IOException("Некорректный JSON", e);
        }
        if (response == null) {
            throw new IOException("Пустой ответ (lines)");
        }
        if (!response.success) {
            String err = response.error != null ? response.error : "success=false";
            Log.e(TAG, "API error (lines): " + err);
            throw new IOException(err);
        }
        if (response.data == null) {
            throw new IOException("data == null (lines)");
        }
        int n = response.data.lower_lines != null ? response.data.lower_lines.size() : 0;
        Log.d(TAG, "lines: lower_lines=" + n);
        return response.data;
    }

    // ==================== Построение CSV ====================

    public static class BuildResult {
        public List<String[]> rows = new ArrayList<>();
        public int skippedNonLatinGroups = 0;
        public int skippedEmptyUpperGroups = 0;
        public int skippedBrakeGroups = 0;
        public int totalDataGroups = 0;
    }

    public BuildResult buildCsvRows(CatalogModels.LinesData data) {
        BuildResult result = new BuildResult();
        if (data == null || data.lower_lines == null) {
            Log.w(TAG, "buildCsvRows: data или lower_lines == null");
            return result;
        }

        Map<Integer, List<Group>> columnGroups = new LinkedHashMap<>();
        Map<String, Group> groupsByName = new LinkedHashMap<>();

        for (CatalogModels.LowerLine ll : data.lower_lines) {

            if (ll == null) {
                continue;
            }
            if (ll.is_brake) {
                result.skippedBrakeGroups++;
                continue;
            }
            if (ll.upper_lines == null || ll.upper_lines.isEmpty()) {
                result.skippedEmptyUpperGroups++;
                continue;
            }
            String name = ll.name != null ? ll.name.trim() : "";
            if (!name.isEmpty()) {
                char first = name.charAt(0);
                Log.d(TAG, "lower_line name='" + name + "' firstChar=U+"
                        + String.format("%04X", (int) first) + " (" + first + ")");
            }
            if (name.isEmpty()) {
                result.skippedNonLatinGroups++;
                continue;
            }
            char first = Character.toUpperCase(name.charAt(0));
            if (first < 'A' || first > 'Z') {
                result.skippedNonLatinGroups++;
                continue;
            }
            int columnIndex = first - 'A';

            int number = extractNumber(name);
            if (number < 0) {
                result.skippedNonLatinGroups++;
                continue;
            }

            Group group = groupsByName.get(name);
            if (group == null) {
                group = new Group();
                group.name = name;
                group.number = number;
                group.columnIndex = columnIndex;
                group.upperLines = new ArrayList<>(ll.upper_lines);
                groupsByName.put(name, group);
            } else {
                if (group.upperLines == null) {
                    group.upperLines = new ArrayList<>();
                }
                group.upperLines.addAll(ll.upper_lines);
            }
        }

        for (Group group : groupsByName.values()) {
            if (group.upperLines != null) {
                Collections.sort(group.upperLines, new Comparator<CatalogModels.UpperLine>() {
                    @Override
                    public int compare(CatalogModels.UpperLine a, CatalogModels.UpperLine b) {
                        int sa = a != null ? a.sort_order : 0;
                        int sb = b != null ? b.sort_order : 0;
                        return Integer.compare(sa, sb);
                    }
                });
            }
        }

        for (Group group : groupsByName.values()) {
            List<Group> list = columnGroups.get(group.columnIndex);
            if (list == null) {
                list = new ArrayList<>();
                columnGroups.put(group.columnIndex, list);
            }
            list.add(group);
        }

        if (columnGroups.isEmpty()) {
            Log.w(TAG, "buildCsvRows: пустой columnGroups. brake="
                    + result.skippedBrakeGroups
                    + ", emptyUpper=" + result.skippedEmptyUpperGroups
                    + ", nonLatin=" + result.skippedNonLatinGroups);
            return result;
        }

        int maxColumn = 0;
        for (Integer col : columnGroups.keySet()) {
            if (col > maxColumn) {
                maxColumn = col;
            }
        }
        int columnCount = maxColumn + 1;

        List<List<String>> columnCells = new ArrayList<>();
        for (int col = 0; col < columnCount; col++) {
            List<String> cells = new ArrayList<>();
            List<Group> groups = columnGroups.get(col);
            if (groups != null) {
                for (Group group : groups) {
                    for (CatalogModels.UpperLine upper : group.upperLines) {
                        if (upper == null) {
                            continue;
                        }
                        int length = upper.length_mm != null
                                ? (int) Math.round(upper.length_mm)
                                : 0;
                        cells.add(length + "/" + group.number);
                        result.totalDataGroups++;
                    }
                }
            }
            columnCells.add(cells);
        }

        int maxRows = 0;
        for (List<String> cells : columnCells) {
            if (cells.size() > maxRows) {
                maxRows = cells.size();
            }
        }

        for (int r = 0; r < maxRows; r++) {
            String[] row = new String[columnCount];
            for (int c = 0; c < columnCount; c++) {
                List<String> cells = columnCells.get(c);
                row[c] = (r < cells.size()) ? cells.get(r) : "";
            }
            result.rows.add(row);
        }

        Log.d(TAG, "buildCsvRows: rows=" + result.rows.size()
                + ", columns=" + columnCount
                + ", brake=" + result.skippedBrakeGroups
                + ", emptyUpper=" + result.skippedEmptyUpperGroups
                + ", nonLatin=" + result.skippedNonLatinGroups);
        return result;
    }

    private int extractNumber(String name) {
        if (name == null) {
            return -1;
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        if (digits.length() == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(digits.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static class Group {
        String name;
        int number;
        int columnIndex;
        List<CatalogModels.UpperLine> upperLines = new ArrayList<>();
    }
}