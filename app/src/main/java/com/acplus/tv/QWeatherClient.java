package com.acplus.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.json.JSONArray;

public final class QWeatherClient {

    public static final class Result {
        public final String city;
        public final String skycon;
        public final boolean day;
        public final double temperatureC;
        public final Integer highC;
        public final Integer lowC;
        public final String alertTitle;
        public final int[] dailyMinC;
        public final int[] dailyMaxC;
        public final String[] dailySkyconDay;
        public final String[] dailyTextDay;
        public final String nowText;

        public final String aqi;

        // Raw QWeather condition code for the current conditions (PNG icon lookup).
        public final String nowCode;
        // Daytime condition codes, one per day.
        public final String[] dailyCode;
        // Forecast dates ("yyyy-MM-dd"), one per day, "" when missing.
        public final String[] dailyDate;
        // Sunrise/sunset ("HH:mm" local time), one per day, "" when missing.
        public final String[] sunrise;
        public final String[] sunset;
        // Daytime precipitation (mm) and wind speed (m/s), one per day, NaN when missing.
        public final double[] dailyPrecipMm;
        public final double[] dailyWindMs;
        // Daytime wind direction compass (e.g. "ne"), one per day, "" when missing.
        public final String[] dailyWindDir;
        // Hourly forecast, up to 24 entries; empty when the hourly call failed.
        public final long[] hourlyTimeMs;
        public final int[] hourlyTempC;
        public final String[] hourlyCode;
        // Hourly condition text (QWeather original, e.g. "多云"), one per
        // hour, "" when missing — the detail line shows it after the time.
        public final String[] hourlyText;
        public final double[] hourlyPrecipMm;
        public final double[] hourlyWindMs;

        // Current conditions, from /weather/v1/current (already fetched,
        // only temperature / condition / day were kept).
        public final double feelsLikeC; // NaN when missing
        public final double humidity; // 0-1, NaN when missing
        public final double pressureHpa; // NaN when missing
        public final double visibilityKm; // NaN when missing
        public final double dewPointC; // NaN when missing
        public final double cloudCover; // 0-1, NaN when missing
        public final double uvIndexNow; // NaN when missing
        public final String windDirNow;
        public final double windMsNow; // NaN when missing
        public final double windGustMs; // NaN when missing
        // Air quality, from /airquality/v1/current (already fetched, only
        // the combined "空气良 54" text was kept).
        public final String aqiValue;
        public final String aqiCategory;
        public final double pm25; // ug/m3, NaN when missing
        public final double pm10;
        public final double o3;
        public final double no2;
        public final double so2;
        public final double co; // mg/m3, NaN when missing
        public final String primaryPollutant;
        // Daily extras, from /weather/v1/daily (already fetched, not kept).
        public final double[] dailyUvMax; // NaN when missing
        public final String[] dailyMoonrise; // "HH:mm", "" when missing
        public final String[] dailyMoonset;
        public final String[] dailyMoonPhase; // e.g. "full-moon", "" when missing
        public final String[] dailyNightCode;
        public final String[] dailyNightText;
        public final double[] dailyPrecipProb; // 0-1, NaN when missing
        // Hourly extras, from /weather/v1/hourly (already fetched, not kept).
        public final int[] hourlyFeelsLikeC; // Integer.MIN_VALUE when missing
        public final double[] hourlyPop; // 0-1, NaN when missing
        public final String[] hourlyWindDir;
        // Life indices, from /v7/indices/1d type=0 (new sixth request,
        // same host and key). Empty when the call failed.
        public final String[] indexTypes;
        public final String[] indexNames;
        public final String[] indexCategories;
        public final String[] indexTexts;

        Result(String str, double d, String str2, Integer high, Integer low, String alert, int[] dailyMin, int[] dailyMax, String[] dailyDay, String[] textDay, boolean day, String aqi, String nowText,
               String nowCode, String[] dailyCode, String[] dailyDate, String[] sunrise, String[] sunset,
               double[] dailyPrecipMm, double[] dailyWindMs, String[] dailyWindDir,
               long[] hourlyTimeMs, int[] hourlyTempC, String[] hourlyCode, String[] hourlyText, double[] hourlyPrecipMm, double[] hourlyWindMs,
               double feelsLikeC, double humidity, double pressureHpa, double visibilityKm, double dewPointC,
               double cloudCover, double uvIndexNow, String windDirNow, double windMsNow, double windGustMs,
               String aqiValue, String aqiCategory, double pm25, double pm10, double o3, double no2, double so2, double co,
               String primaryPollutant,
               double[] dailyUvMax, String[] dailyMoonrise, String[] dailyMoonset, String[] dailyMoonPhase,
               String[] dailyNightCode, String[] dailyNightText, double[] dailyPrecipProb,
               int[] hourlyFeelsLikeC, double[] hourlyPop, String[] hourlyWindDir,
               String[] indexTypes, String[] indexNames, String[] indexCategories, String[] indexTexts) {
            this.city = str;
            this.temperatureC = d;
            this.skycon = str2;
            this.day = day;
            this.aqi = aqi;
            this.highC = high;
            this.lowC = low;
            this.alertTitle = alert;
            this.dailyMinC = dailyMin;
            this.dailyMaxC = dailyMax;
            this.dailySkyconDay = dailyDay;
            this.dailyTextDay = textDay;
            this.nowText = nowText;
            this.nowCode = nowCode;
            this.dailyCode = dailyCode;
            this.dailyDate = dailyDate;
            this.sunrise = sunrise;
            this.sunset = sunset;
            this.dailyPrecipMm = dailyPrecipMm;
            this.dailyWindMs = dailyWindMs;
            this.dailyWindDir = dailyWindDir;
            this.hourlyTimeMs = hourlyTimeMs;
            this.hourlyTempC = hourlyTempC;
            this.hourlyCode = hourlyCode;
            this.hourlyText = hourlyText;
            this.hourlyPrecipMm = hourlyPrecipMm;
            this.hourlyWindMs = hourlyWindMs;
            this.feelsLikeC = feelsLikeC;
            this.humidity = humidity;
            this.pressureHpa = pressureHpa;
            this.visibilityKm = visibilityKm;
            this.dewPointC = dewPointC;
            this.cloudCover = cloudCover;
            this.uvIndexNow = uvIndexNow;
            this.windDirNow = windDirNow;
            this.windMsNow = windMsNow;
            this.windGustMs = windGustMs;
            this.aqiValue = aqiValue;
            this.aqiCategory = aqiCategory;
            this.pm25 = pm25;
            this.pm10 = pm10;
            this.o3 = o3;
            this.no2 = no2;
            this.so2 = so2;
            this.co = co;
            this.primaryPollutant = primaryPollutant;
            this.dailyUvMax = dailyUvMax;
            this.dailyMoonrise = dailyMoonrise;
            this.dailyMoonset = dailyMoonset;
            this.dailyMoonPhase = dailyMoonPhase;
            this.dailyNightCode = dailyNightCode;
            this.dailyNightText = dailyNightText;
            this.dailyPrecipProb = dailyPrecipProb;
            this.hourlyFeelsLikeC = hourlyFeelsLikeC;
            this.hourlyPop = hourlyPop;
            this.hourlyWindDir = hourlyWindDir;
            this.indexTypes = indexTypes;
            this.indexNames = indexNames;
            this.indexCategories = indexCategories;
            this.indexTexts = indexTexts;
        }
    }
    private static ExecutorService newIdlePool(int threads) {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                threads, threads, 60L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<Runnable>());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final ExecutorService EXECUTOR = newIdlePool(1);
    // Parallel-fetch pool (user 2026-12-06 perf fix): the six QWeather
    // calls in fetch() are independent, so they run together here instead
    // of one after another. One load at a time (see the in-flight guard
    // in Weather.kt), so six threads is the most this pool ever needs.
    private static final ExecutorService FETCH_POOL = newIdlePool(6);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicLong LOAD_SEQ = new AtomicLong();

    public interface Callback {
        void onResult(Result result);
    }

    QWeatherClient() {
    }

    private static volatile Context sAppContext;

    public static void load(final Context context, final Callback callback) {
        if (context != null) sAppContext = context.getApplicationContext();
        final long seq = LOAD_SEQ.incrementAndGet();
        EXECUTOR.execute(new Runnable() {
            @Override
            public final void run() {
                final Result[] holder = new Result[1];
                try {
                    holder[0] = fetch(context);
                } catch (Exception unused) {
                    holder[0] = null;
                }
                if (seq != LOAD_SEQ.get()) return;
                MAIN.post(new Runnable() {
                    @Override
                    public final void run() {
                        callback.onResult(holder[0]);
                    }
                });
            }
        });
    }

    private static String[] chosenWeatherCity(Context context, SharedPreferences launcherPrefs) {
        if (!launcherPrefs.getString("weather_city", "").trim().isEmpty()) return null;
        SharedPreferences weather = context.getSharedPreferences("weather", 0);
        if (!weather.getBoolean("chosen", false)) return null;
        float lat = weather.getFloat("lat", Float.NaN);
        float lon = weather.getFloat("lon", Float.NaN);
        if (Float.isNaN(lat) || Float.isNaN(lon)) return null;
        String place = weather.getString("place", "").trim();
        if (place.isEmpty()) return null;
        return new String[]{"", place, String.valueOf(lat), String.valueOf(lon)};
    }

    // Await one parallel fetchJson call. Mandatory: a failure is rethrown
    // so the whole fetch fails, exactly as a direct fetchJson call did.
    private static JSONObject awaitMandatory(Future<JSONObject> future) throws Exception {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new Exception(e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new Exception(cause);
        }
    }

    // Await one parallel fetchJson call. Optional: a failure leaves that
    // section null, exactly as the old per-call try/catch did.
    private static JSONObject awaitOptional(Future<JSONObject> future) {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException e) {
            return null;
        } catch (Exception unused) {
            return null;
        }
    }

    private static Result fetch(Context context) throws Exception {
        SharedPreferences prefs = Config.prefs(context);
        final String key = prefs.getString("weather_qweather_key", "").trim();
        if (key.isEmpty()) {
            return null;
        }
        final String host = prefs.getString("weather_qweather_host", "").trim();
        if (host.isEmpty() || host.contains("/")) {
            return null;
        }
        String[] city = chosenWeatherCity(context, prefs);
        if (city == null) {
            city = CityLookup.resolveCity(context, prefs);
        }
        if (city == null) {
            return null;
        }
        final String lat = String.format(Locale.US, "%.2f", Double.parseDouble(city[2]));
        final String lon = String.format(Locale.US, "%.2f", Double.parseDouble(city[3]));
        // Parallel fetch (user 2026-12-06 perf fix): the six calls below
        // used to run one after another, so the total wait was the sum of
        // all six round trips. They are independent — same host, key and
        // location, different paths — so submit them together and wait for
        // the slowest one. daily + current stay mandatory: a failure fails
        // the whole fetch, as before. warning / air / hourly / indices
        // stay optional: a failure leaves that section null, as before.
        // fetchJson itself is untouched.
        Future<JSONObject> dailyFuture = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
            @Override
            public JSONObject call() throws Exception {
                return fetchJson(host, key, "/weather/v1/daily/" + lat + "/" + lon + "?days=7&localTime=true&lang=zh-hans");
            }
        });
        Future<JSONObject> currentFuture = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
            @Override
            public JSONObject call() throws Exception {
                return fetchJson(host, key, "/weather/v1/current/" + lat + "/" + lon + "?localTime=true&lang=zh-hans");
            }
        });
        Future<JSONObject> warningFuture = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
            @Override
            public JSONObject call() throws Exception {
                return fetchJson(host, key, "/weatheralert/v1/current/" + lat + "/" + lon + "?localTime=true&lang=zh-hans");
            }
        });
        Future<JSONObject> airFuture = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
            @Override
            public JSONObject call() throws Exception {
                return fetchJson(host, key, "/airquality/v1/current/" + lat + "/" + lon + "?lang=zh-hans");
            }
        });
        Future<JSONObject> hourlyFuture = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
            @Override
            public JSONObject call() throws Exception {
                return fetchJson(host, key, "/weather/v1/hourly/" + lat + "/" + lon + "?hours=24&localTime=true&lang=zh-hans");
            }
        });
        Future<JSONObject> indicesFuture = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
            @Override
            public JSONObject call() throws Exception {
                return fetchJson(host, key, "/v7/indices/1d?type=0&location=" + lon + "," + lat + "&lang=zh-hans");
            }
        });
        JSONObject daily;
        JSONObject current;
        JSONObject warning;
        JSONObject air;
        JSONObject hourly;
        JSONObject indices;
        try {
            daily = awaitMandatory(dailyFuture);
            current = awaitMandatory(currentFuture);
            warning = awaitOptional(warningFuture);
            air = awaitOptional(airFuture);
            hourly = awaitOptional(hourlyFuture);
            // Life indices are a v7 endpoint (there is no v1 indices API); same
            // host and key, location is "lon,lat". type=0 returns all 16 index
            // types in one call. A failure here only hides the indices section.
            indices = awaitOptional(indicesFuture);
        } finally {
            dailyFuture.cancel(true);
            currentFuture.cancel(true);
            warningFuture.cancel(true);
            airFuture.cancel(true);
            hourlyFuture.cancel(true);
            indicesFuture.cancel(true);
        }

        JSONArray days = daily.optJSONArray("days");
        if (days == null || days.length() == 0) {
            return null;
        }
        JSONObject today = days.optJSONObject(0);
        if (today == null) {
            return null;
        }
        boolean isDay = isDayNow(today.optJSONObject("astro"));
        double temp = valueOf(current.optJSONObject("temperature"));
        String nowCode = codeOf(current.optJSONObject("condition"));
        String nowText = textOf(current.optJSONObject("condition"));
        String skycon = skyconFor(nowCode, isDay);
        // Current extras the API already returns (docs: /weather/v1/current).
        double feelsLike = valueOf(current.optJSONObject("feelsLike"));
        double humidity = current.optDouble("humidity", Double.NaN);
        double pressure = valueOf(current.optJSONObject("pressure"));
        // v1 returns visibility in meters (docs: /resource/unit); Result.visibilityKm is km.
        double visibility = valueOf(current.optJSONObject("visibility")) / 1000.0;
        double dewPoint = valueOf(current.optJSONObject("dewPoint"));
        double cloudCover = current.optDouble("cloudCover", Double.NaN);
        double uvNow = current.optDouble("uvIndex", Double.NaN);
        String windDirNow = "";
        double windMsNow = Double.NaN;
        double windGustMs = valueOf(current.optJSONObject("windGust"));
        JSONObject nowWind = current.optJSONObject("wind");
        if (nowWind != null) {
            windMsNow = valueOf(nowWind.optJSONObject("speed"));
            JSONObject wdir = nowWind.optJSONObject("direction");
            if (wdir != null) windDirNow = wdir.optString("compass", "").trim();
        }
        if (Double.isNaN(temp)) {
            return null;
        }

        Integer high = null;
        Integer low = null;
        double max = valueOf(today.optJSONObject("temperatureMax"));
        double min = valueOf(today.optJSONObject("temperatureMin"));
        if (!Double.isNaN(max)) high = (int) Math.round(max);
        if (!Double.isNaN(min)) low = (int) Math.round(min);

        int[] dailyMin = new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        int[] dailyMax = new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        String[] dailyDay = new String[]{"", "", "", "", "", "", ""};
        String[] textDay = new String[]{"", "", "", "", "", "", ""};
        String[] dailyCode = new String[]{"", "", "", "", "", "", ""};
        String[] dailyDate = new String[]{"", "", "", "", "", "", ""};
        String[] sunrise = new String[]{"", "", "", "", "", "", ""};
        String[] sunset = new String[]{"", "", "", "", "", "", ""};
        double[] dailyPrecipMm = new double[]{Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        double[] dailyWindMs = new double[]{Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        String[] dailyWindDir = new String[]{"", "", "", "", "", "", ""};
        double[] dailyUvMax = new double[]{Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        String[] dailyMoonrise = new String[]{"", "", "", "", "", "", ""};
        String[] dailyMoonset = new String[]{"", "", "", "", "", "", ""};
        String[] dailyMoonPhase = new String[]{"", "", "", "", "", "", ""};
        String[] dailyNightCode = new String[]{"", "", "", "", "", "", ""};
        String[] dailyNightText = new String[]{"", "", "", "", "", "", ""};
        double[] dailyPrecipProb = new double[]{Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        for (int i = 0; i < 7 && i < days.length(); i++) {
            JSONObject day = days.optJSONObject(i);
            if (day == null) continue;
            JSONObject dayPart = day.optJSONObject("daytime");
            dailyDay[i] = skyconFor(codeOf(dayPart == null ? null : dayPart.optJSONObject("condition")), true);
            textDay[i] = textOf(dayPart == null ? null : dayPart.optJSONObject("condition"));
            dailyCode[i] = codeOf(dayPart == null ? null : dayPart.optJSONObject("condition"));
            String start = day.optString("forecastStartTime", "");
            if (start.length() >= 10) dailyDate[i] = start.substring(0, 10);
            JSONObject astro = day.optJSONObject("astro");
            if (astro != null) {
                sunrise[i] = hhmmOf(minutesOf(astro.optString("sunrise", "")));
                sunset[i] = hhmmOf(minutesOf(astro.optString("sunset", "")));
                dailyMoonrise[i] = hhmmOf(minutesOf(astro.optString("moonrise", "")));
                dailyMoonset[i] = hhmmOf(minutesOf(astro.optString("moonset", "")));
                dailyMoonPhase[i] = astro.optString("moonPhase", "").trim();
            }
            dailyUvMax[i] = day.optDouble("uvIndexMax", Double.NaN);
            JSONObject nightPart = day.optJSONObject("nighttime");
            if (nightPart != null) {
                dailyNightCode[i] = codeOf(nightPart.optJSONObject("condition"));
                dailyNightText[i] = textOf(nightPart.optJSONObject("condition"));
            }
            if (dayPart != null) {
                JSONObject precip = dayPart.optJSONObject("precipitation");
                if (precip != null) {
                    dailyPrecipMm[i] = valueOf(precip.optJSONObject("amount"));
                    dailyPrecipProb[i] = precip.optDouble("probability", Double.NaN);
                }
                JSONObject wind = dayPart.optJSONObject("wind");
                if (wind != null) {
                    dailyWindMs[i] = valueOf(wind.optJSONObject("speed"));
                    JSONObject dir = wind.optJSONObject("direction");
                    if (dir != null) dailyWindDir[i] = dir.optString("compass", "").trim();
                }
            }
            double dmin = valueOf(day.optJSONObject("temperatureMin"));
            if (!Double.isNaN(dmin)) dailyMin[i] = (int) Math.round(dmin);
            double dmax = valueOf(day.optJSONObject("temperatureMax"));
            if (!Double.isNaN(dmax)) dailyMax[i] = (int) Math.round(dmax);
        }

        long[] hourlyTimeMs = new long[0];
        int[] hourlyTempC = new int[0];
        String[] hourlyCode = new String[0];
        String[] hourlyText = new String[0];
        double[] hourlyPrecipMm = new double[0];
        double[] hourlyWindMs = new double[0];
        int[] hourlyFeelsLikeC = new int[0];
        double[] hourlyPop = new double[0];
        String[] hourlyWindDir = new String[0];
        if (hourly != null) {
            JSONArray hours = hourly.optJSONArray("hours");
            if (hours != null) {
                int n = Math.min(24, hours.length());
                hourlyTimeMs = new long[n];
                hourlyTempC = new int[n];
                hourlyCode = new String[n];
                hourlyText = new String[n];
                hourlyPrecipMm = new double[n];
                hourlyWindMs = new double[n];
                hourlyFeelsLikeC = new int[n];
                hourlyPop = new double[n];
                hourlyWindDir = new String[n];
                for (int i = 0; i < n; i++) {
                    JSONObject hour = hours.optJSONObject(i);
                    hourlyTimeMs[i] = -1;
                    hourlyTempC[i] = Integer.MIN_VALUE;
                    hourlyCode[i] = "";
                    hourlyText[i] = "";
                    hourlyPrecipMm[i] = Double.NaN;
                    hourlyWindMs[i] = Double.NaN;
                    hourlyFeelsLikeC[i] = Integer.MIN_VALUE;
                    hourlyPop[i] = Double.NaN;
                    hourlyWindDir[i] = "";
                    if (hour == null) continue;
                    hourlyTimeMs[i] = epochOf(hour.optString("forecastTime", ""));
                    double t = valueOf(hour.optJSONObject("temperature"));
                    if (!Double.isNaN(t)) hourlyTempC[i] = (int) Math.round(t);
                    double fl = valueOf(hour.optJSONObject("feelsLike"));
                    if (!Double.isNaN(fl)) hourlyFeelsLikeC[i] = (int) Math.round(fl);
                    hourlyCode[i] = codeOf(hour.optJSONObject("condition"));
                    hourlyText[i] = textOf(hour.optJSONObject("condition"));
                    JSONObject hPrecip = hour.optJSONObject("precipitation");
                    if (hPrecip != null) {
                        hourlyPrecipMm[i] = valueOf(hPrecip.optJSONObject("amount"));
                        hourlyPop[i] = hPrecip.optDouble("probability", Double.NaN);
                    }
                    JSONObject hWind = hour.optJSONObject("wind");
                    if (hWind != null) {
                        hourlyWindMs[i] = valueOf(hWind.optJSONObject("speed"));
                        JSONObject hdir = hWind.optJSONObject("direction");
                        if (hdir != null) hourlyWindDir[i] = hdir.optString("compass", "").trim();
                    }
                }
            }
        }

        // Air extras: AQI value/category split out of the combined text,
        // primary pollutant, and the six pollutant concentrations
        // (docs: /airquality/v1/current, pollutants[].concentration.value).
        String aqiValue = "";
        String aqiCategory = "";
        double pm25 = Double.NaN;
        double pm10 = Double.NaN;
        double o3 = Double.NaN;
        double no2 = Double.NaN;
        double so2 = Double.NaN;
        double co = Double.NaN;
        String primaryPollutant = "";
        if (air != null) {
            JSONObject chosen = pickAqiIndex(air);
            if (chosen != null) {
                aqiValue = chosen.optString("aqiDisplay", "").trim();
                aqiCategory = chosen.optString("category", "").trim();
            }
            JSONObject primary = air.optJSONObject("primaryPollutant");
            if (primary != null) primaryPollutant = primary.optString("name", "").trim();
            JSONArray pollutants = air.optJSONArray("pollutants");
            if (pollutants != null) {
                for (int i = 0; i < pollutants.length(); i++) {
                    JSONObject p = pollutants.optJSONObject(i);
                    if (p == null) continue;
                    double v = valueOf(p.optJSONObject("concentration"));
                    if (Double.isNaN(v)) continue;
                    switch (p.optString("code", "")) {
                        case "pm2p5": pm25 = v; break;
                        case "pm10": pm10 = v; break;
                        case "o3": o3 = v; break;
                        case "no2": no2 = v; break;
                        case "so2": so2 = v; break;
                        case "co": co = v; break;
                        default: break;
                    }
                }
            }
        }

        // Life indices: keep only entries with a name and a category; the
        // API returns one entry per type for today (type=0 asks for all).
        java.util.ArrayList<String> idxTypes = new java.util.ArrayList<>();
        java.util.ArrayList<String> idxNames = new java.util.ArrayList<>();
        java.util.ArrayList<String> idxCategories = new java.util.ArrayList<>();
        java.util.ArrayList<String> idxTexts = new java.util.ArrayList<>();
        if (indices != null) {
            JSONArray list = indices.optJSONArray("daily");
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) continue;
                    String name = item.optString("name", "").trim();
                    String category = item.optString("category", "").trim();
                    if (name.isEmpty() || category.isEmpty()) continue;
                    idxTypes.add(item.optString("type", "").trim());
                    idxNames.add(name);
                    idxCategories.add(category);
                    idxTexts.add(item.optString("text", "").trim());
                }
            }
        }
        String[] indexTypes = idxTypes.toArray(new String[0]);
        String[] indexNames = idxNames.toArray(new String[0]);
        String[] indexCategories = idxCategories.toArray(new String[0]);
        String[] indexTexts = idxTexts.toArray(new String[0]);

        return new Result(city[1], temp, skycon, high, low, pickAlertTitle(warning),
                dailyMin, dailyMax, dailyDay, textDay, isDay, pickAqiText(air), nowText, nowCode,
                dailyCode, dailyDate, sunrise, sunset, dailyPrecipMm, dailyWindMs, dailyWindDir,
                hourlyTimeMs, hourlyTempC, hourlyCode, hourlyText, hourlyPrecipMm, hourlyWindMs,
                feelsLike, humidity, pressure, visibility, dewPoint,
                cloudCover, uvNow, windDirNow, windMsNow, windGustMs,
                aqiValue, aqiCategory, pm25, pm10, o3, no2, so2, co, primaryPollutant,
                dailyUvMax, dailyMoonrise, dailyMoonset, dailyMoonPhase,
                dailyNightCode, dailyNightText, dailyPrecipProb,
                hourlyFeelsLikeC, hourlyPop, hourlyWindDir,
                indexTypes, indexNames, indexCategories, indexTexts);
    }

    private static String pickAlertTitle(JSONObject warning) {
        if (warning == null) return null;
        JSONArray alerts = warning.optJSONArray("alerts");
        if (alerts == null) return null;
        String bestTitle = null;
        int bestLevel = -1;
        for (int i = 0; i < alerts.length(); i++) {
            JSONObject item = alerts.optJSONObject(i);
            if (item == null) continue;
            JSONObject messageType = item.optJSONObject("messageType");
            if (messageType != null && "cancel".equals(messageType.optString("code", ""))) continue;
            String headline = item.optString("headline", "").trim();
            if (headline.isEmpty()) continue;
            int level = severityRank(item.optString("severity", ""));
            if (level > bestLevel) {
                bestLevel = level;
                bestTitle = headline;
            }
        }
        return bestTitle;
    }

    private static int severityRank(String severity) {
        if ("extreme".equals(severity)) return 4;
        if ("severe".equals(severity)) return 3;
        if ("moderate".equals(severity)) return 2;
        if ("minor".equals(severity)) return 1;
        return 0;
    }

    // Prefer the cn-mee index, fall back to cn-mee-1h when it is absent.
    private static JSONObject pickAqiIndex(JSONObject air) {
        if (air == null) return null;
        JSONArray indexes = air.optJSONArray("indexes");
        if (indexes == null) return null;
        JSONObject chosen = null;
        for (int i = 0; i < indexes.length(); i++) {
            JSONObject item = indexes.optJSONObject(i);
            if (item == null) continue;
            String code = item.optString("code", "").trim();
            if ("cn-mee".equals(code)) {
                chosen = item;
                break;
            }
            if (chosen == null && "cn-mee-1h".equals(code)) chosen = item;
        }
        return chosen;
    }

    private static String pickAqiText(JSONObject air) {
        JSONObject chosen = pickAqiIndex(air);
        if (chosen == null) return null;
        String display = chosen.optString("aqiDisplay", "").trim();
        if (display.isEmpty()) return null;
        String category = chosen.optString("category", "").trim();
        return category.isEmpty() ? "空气 " + display : "空气" + category + " " + display;
    }

    private static String skyconFor(String code, boolean isDay) {
        String suffix = isDay ? "_DAY" : "_NIGHT";
        if ("100".equals(code)) return "CLEAR" + suffix;
        if ("103".equals(code)) return "PARTLY_CLOUDY" + suffix;
        if ("102".equals(code)) return "LESS_CLOUDY" + suffix;
        if ("101".equals(code) || "104".equals(code)) return "CLOUDY";
        if ("300".equals(code) || "301".equals(code)) return "SHOWER";
        if ("309".equals(code) || "399".equals(code)) return "LIGHT_RAIN";
        if ("302".equals(code) || "303".equals(code) || "304".equals(code)) return "THUNDER_SHOWER";
        if ("305".equals(code) || "314".equals(code)) return "LIGHT_RAIN";
        if ("306".equals(code) || "315".equals(code)) return "MODERATE_RAIN";
        if ("307".equals(code) || "316".equals(code)) return "HEAVY_RAIN";
        if ("308".equals(code) || "310".equals(code) || "311".equals(code) || "312".equals(code) || "317".equals(code) || "318".equals(code)) return "STORM_RAIN";
        if ("313".equals(code)) return "SLEET";
        if ("400".equals(code) || "407".equals(code) || "499".equals(code) || "408".equals(code)) return "LIGHT_SNOW";
        if ("401".equals(code) || "409".equals(code)) return "MODERATE_SNOW";
        if ("402".equals(code) || "410".equals(code)) return "HEAVY_SNOW";
        if ("403".equals(code)) return "STORM_SNOW";
        if ("404".equals(code) || "405".equals(code) || "406".equals(code)) return "SLEET";
        if ("500".equals(code) || "501".equals(code) || "509".equals(code) || "510".equals(code) || "514".equals(code) || "515".equals(code)) return "FOG";
        if ("502".equals(code)) return "LIGHT_HAZE";
        if ("511".equals(code)) return "MODERATE_HAZE";
        if ("512".equals(code) || "513".equals(code)) return "HEAVY_HAZE";
        if ("503".equals(code) || "507".equals(code) || "508".equals(code)) return "SAND";
        if ("504".equals(code)) return "DUST";
        if ("900".equals(code) || "901".equals(code)) return "CLEAR" + suffix;
        return "CLOUDY";
    }

    private static boolean isDayNow(JSONObject astro) {
        try {
            if (astro == null) return true;
            String rise = astro.optString("sunrise", "");
            String set = astro.optString("sunset", "");
            long riseMs = epochOf(rise);
            long setMs = epochOf(set);
            if (riseMs >= 0 && setMs >= 0) {
                long now = System.currentTimeMillis();
                return now >= riseMs && now < setMs;
            }
            Calendar nowCal = Calendar.getInstance();
            int now = nowCal.get(Calendar.HOUR_OF_DAY) * 60 + nowCal.get(Calendar.MINUTE);
            int riseMin = minutesOf(rise);
            int setMin = minutesOf(set);
            if (riseMin < 0 || setMin < 0) return true;
            return now >= riseMin && now < setMin;
        } catch (Exception unused) {
            return true;
        }
    }

    private static long epochOf(String isoDateTime) {
        if (isoDateTime == null || isoDateTime.length() < 16) return -1;
        int t = isoDateTime.indexOf('T');
        if (t < 0 || isoDateTime.length() < t + 6) return -1;
        try {
            int year = Integer.parseInt(isoDateTime.substring(0, 4));
            int month = Integer.parseInt(isoDateTime.substring(5, 7));
            int day = Integer.parseInt(isoDateTime.substring(8, 10));
            // Validate the date up front: a lenient Calendar would silently
            // roll month 13 into next January (and day 32 into next month),
            // so an invalid date must fail here and let the caller fall back.
            if (month < 1 || month > 12 || day < 1 || day > 31) return -1;
            int hour = Integer.parseInt(isoDateTime.substring(t + 1, t + 3));
            int minute = Integer.parseInt(isoDateTime.substring(t + 4, t + 6));
            int second = 0;
            int i = t + 6;
            if (i < isoDateTime.length() && isoDateTime.charAt(i) == ':') {
                if (isoDateTime.length() < i + 3) return -1;
                second = Integer.parseInt(isoDateTime.substring(i + 1, i + 3));
                i += 3;
            }
            if (i >= isoDateTime.length()) return -1;
            char sign = isoDateTime.charAt(i);
            int offsetMinutes;
            if (sign == 'Z' || sign == 'z') {
                offsetMinutes = 0;
            } else if (sign == '+' || sign == '-') {
                if (isoDateTime.length() < i + 3) return -1;
                int offHour = Integer.parseInt(isoDateTime.substring(i + 1, i + 3));
                int offMinute = 0;
                if (isoDateTime.length() >= i + 6 && isoDateTime.charAt(i + 3) == ':') {
                    offMinute = Integer.parseInt(isoDateTime.substring(i + 4, i + 6));
                } else if (isoDateTime.length() >= i + 5) {
                    offMinute = Integer.parseInt(isoDateTime.substring(i + 3, i + 5));
                }
                if (offHour > 23 || offMinute > 59) return -1;
                offsetMinutes = offHour * 60 + offMinute;
                if (sign == '-') offsetMinutes = -offsetMinutes;
            } else {
                return -1;
            }
            Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            // Non-lenient: an out-of-range field (e.g. Feb 30, hour 24) throws
            // instead of silently rolling into the next day/month, and the
            // catch below turns it into -1 so the caller falls back.
            c.setLenient(false);
            c.set(year, month - 1, day, hour, minute, second);
            c.set(Calendar.MILLISECOND, 0);
            return c.getTimeInMillis() - offsetMinutes * 60_000L;
        } catch (Exception unused) {
            return -1;
        }
    }

    private static int minutesOf(String isoDateTime) {
        if (isoDateTime == null || isoDateTime.length() < 16) return -1;
        int t = isoDateTime.indexOf('T');
        if (t < 0 || isoDateTime.length() < t + 6) return -1;
        try {
            int hour = Integer.parseInt(isoDateTime.substring(t + 1, t + 3));
            int minute = Integer.parseInt(isoDateTime.substring(t + 4, t + 6));
            return hour * 60 + minute;
        } catch (NumberFormatException unused) {
            return -1;
        }
    }

    private static String hhmmOf(int minutes) {
        if (minutes < 0) return "";
        return String.format(Locale.US, "%02d:%02d", minutes / 60, minutes % 60);
    }

    private static String codeOf(JSONObject condition) {
        if (condition == null) return "";
        return condition.optString("code", "").trim();
    }

    private static String textOf(JSONObject condition) {
        if (condition == null) return "";
        return condition.optString("text", "").trim();
    }

    private static double valueOf(JSONObject valueObj) {
        if (valueObj == null) return Double.NaN;
        return valueObj.optDouble("value", Double.NaN);
    }

    /**
     * Synchronous multi-city weather summary for Voice Assistant (used for China IP queries).
     * Returns null if QWeather key/host is missing or the city cannot be resolved.
     */
    public static String queryCitySummary(Context context, String cityName) {
        if (context == null || cityName == null || cityName.trim().isEmpty()) return null;
        sAppContext = context.getApplicationContext();
        SharedPreferences prefs = Config.prefs(context);
        final String key = prefs.getString("weather_qweather_key", "").trim();
        final String host = prefs.getString("weather_qweather_host", "").trim();
        if (key.isEmpty() || host.isEmpty() || host.contains("/")) return null;

        String resolvedName = cityName.trim();
        String lat = null;
        String lon = null;
        String[] local = CityLookup.cityEntry(context, resolvedName);
        if (local != null && local.length >= 4) {
            resolvedName = local[0];
            lat = String.format(Locale.US, "%.2f", Double.parseDouble(local[2]));
            lon = String.format(Locale.US, "%.2f", Double.parseDouble(local[3]));
        } else {
            try {
                String enc = java.net.URLEncoder.encode(resolvedName, "UTF-8");
                JSONObject geo = fetchJson(host, key, "/geo/v2/city/lookup?location=" + enc + "&number=1&lang=zh");
                JSONArray locs = geo.optJSONArray("location");
                if (locs != null && locs.length() > 0) {
                    JSONObject loc = locs.getJSONObject(0);
                    String n = loc.optString("name", "").trim();
                    if (!n.isEmpty()) resolvedName = n;
                    lat = String.format(Locale.US, "%.2f", Double.parseDouble(loc.getString("lat")));
                    lon = String.format(Locale.US, "%.2f", Double.parseDouble(loc.getString("lon")));
                }
            } catch (Exception ignored) {
            }
        }
        if (lat == null || lon == null) return null;

        final String fLat = lat;
        final String fLon = lon;
        try {
            Future<JSONObject> curF = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
                @Override
                public JSONObject call() throws Exception {
                    return fetchJson(host, key, "/weather/v1/current/" + fLat + "/" + fLon + "?localTime=true&lang=zh-hans");
                }
            });
            Future<JSONObject> dayF = FETCH_POOL.submit(new java.util.concurrent.Callable<JSONObject>() {
                @Override
                public JSONObject call() throws Exception {
                    return fetchJson(host, key, "/weather/v1/daily/" + fLat + "/" + fLon + "?days=4&localTime=true&lang=zh-hans");
                }
            });
            JSONObject cur = awaitOptional(curF);
            JSONObject daily = awaitOptional(dayF);
            if (cur == null && daily == null) return null;

            StringBuilder sb = new StringBuilder();
            if (cur != null) {
                double t = valueOf(cur.optJSONObject("temperature"));
                String text = textOf(cur.optJSONObject("condition"));
                double hum = cur.optDouble("humidity", Double.NaN);
                sb.append(resolvedName).append(" 当前 ");
                if (!Double.isNaN(t)) sb.append(Math.round(t)).append("°C");
                if (text != null && !text.isEmpty()) sb.append("，").append(text);
                if (!Double.isNaN(hum)) {
                    int pct = (int) Math.round(hum <= 1.0 ? hum * 100.0 : hum);
                    sb.append("，湿度 ").append(pct).append("%");
                }
                sb.append("。");
            }
            JSONArray days = daily != null ? daily.optJSONArray("days") : null;
            if (days != null && days.length() > 0) {
                String[] labels = {"今天", "明天", "后天"};
                sb.append("\n未来预报：");
                for (int i = 0; i < Math.min(days.length(), 4); i++) {
                    JSONObject d = days.optJSONObject(i);
                    if (d == null) continue;
                    String label = i < labels.length ? labels[i] : d.optString("forecastStart", "").substring(0, Math.min(10, d.optString("forecastStart", "").length()));
                    JSONObject dayPart = d.optJSONObject("daytime");
                    String cond = dayPart != null ? textOf(dayPart.optJSONObject("condition")) : "";
                    double lo = valueOf(d.optJSONObject("temperatureMin"));
                    double hi = valueOf(d.optJSONObject("temperatureMax"));
                    sb.append(label).append(" ");
                    if (cond != null && !cond.isEmpty()) sb.append(cond).append(" ");
                    if (!Double.isNaN(lo) && !Double.isNaN(hi)) {
                        sb.append(Math.round(lo)).append("°C~").append(Math.round(hi)).append("°C");
                    }
                    sb.append("；");
                }
            }
            String out = sb.toString().trim();
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject fetchJson(String host, String key, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("https://" + host + path).openConnection();
        Context ctx = sAppContext;
        if (ctx != null) com.acplus.tv.update.LegacyUpdateTls.configure(ctx, c);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("X-QW-Api-Key", key);
        InputStream in = null;
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            in = c.getInputStream();
            String encoding = c.getContentEncoding();
            if (encoding != null && encoding.toLowerCase(Locale.US).contains("gzip")) {
                in = new GZIPInputStream(in);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > 1024 * 1024) throw new Exception("response too large");
                out.write(buf, 0, n);
            }
            in.close();
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            c.disconnect();
        }
    }

}
