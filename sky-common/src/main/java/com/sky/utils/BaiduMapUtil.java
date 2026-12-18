package com.sky.utils;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 百度地图工具类
 * 1. 地理编码：把「中文地址」转成「经度,纬度」
 * 2. 骑行路线规划：算出两点之间的骑行距离（米）
 *
 * 使用前需要在百度地图开放平台申请「服务端」类型的 AK（应用类型选服务端，
 * 并开通「地理编码」和「骑行路线规划」两个服务）。
 * 如果这个 AK 开启了 SN 校验（接口返回 status=211 就是这种情况），
 * 还需要把控制台里 AK 对应的 SK 一起传进来做签名。
 */
@Slf4j
public class BaiduMapUtil {

    /** 地理编码接口 */
    private static final String GEOCODING_URL = "https://api.map.baidu.com/geocoding/v3/";
    /** 骑行路线规划接口（lite 版，只取距离，速度快） */
    private static final String RIDING_URL = "https://api.map.baidu.com/directionlite/v1/riding";
    /** 驾车路线规划接口：骑行算不出距离时（跨城/超远距离）用来兜底 */
    private static final String DRIVING_URL = "https://api.map.baidu.com/directionlite/v1/driving";

    /**
     * 地理编码：地址 -> "经度,纬度"（AK 未开 SN 校验时用这个）
     */
    public static String getCoordinate(String address, String ak) {
        return getCoordinate(address, ak, null);
    }

    /**
     * 地理编码：地址 -> "经度,纬度"
     *
     * @param address 中文地址，例如：北京市海淀区上地十街10号
     * @param ak      百度地图服务端 AK
     * @param sk      百度地图 SK（AK 开了 SN 校验时必填，没开可以传 null）
     * @return "116.307,40.057" 形式的坐标，失败返回 null
     */
    public static String getCoordinate(String address, String ak, String sk) {
        GeoResult geo = geocode(address, ak, sk);
        return geo == null ? null : geo.getCoordinate();
    }

    /**
     * 地理编码（带置信度）：置信度越低说明百度对这个地址越没把握，
     * 常见于「省市区和详细地址对不上」的地址（比如区选错，街道其实是另一个区的）。
     */
    public static GeoResult geocode(String address, String ak, String sk) {
        if (address == null || address.trim().isEmpty()) {
            return null;
        }
        Map<String, String> params = new HashMap<>();
        params.put("address", address);
        params.put("output", "json");

        JSONObject result = request(GEOCODING_URL, params, ak, sk);
        if (result == null) {
            return null;
        }
        if (result.getIntValue("status") != 0) {
            log.error("百度地图-地址解析失败，address={}，status={}，message={}",
                    address, result.getIntValue("status"), result.getString("message"));
            return null;
        }
        try {
            JSONObject res = result.getJSONObject("result");
            JSONObject location = res.getJSONObject("location");
            String coordinate = location.getBigDecimal("lng") + "," + location.getBigDecimal("lat");
            return new GeoResult(coordinate, res.getIntValue("confidence"), res.getString("level"));
        } catch (Exception e) {
            log.error("百度地图-地址解析返回格式异常，address={}，响应={}", address, result.toJSONString(), e);
            return null;
        }
    }

    /** 地理编码结果：坐标 + 置信度 + 匹配到的层级 */
    public static class GeoResult {
        private final String coordinate;
        private final int confidence;
        private final String level;

        public GeoResult(String coordinate, int confidence, String level) {
            this.coordinate = coordinate;
            this.confidence = confidence;
            this.level = level;
        }

        /** 经度,纬度 */
        public String getCoordinate() {
            return coordinate;
        }

        /** 置信度 0-100，越高越准 */
        public int getConfidence() {
            return confidence;
        }

        /** 百度匹配到的层级，如「区县」「门址」「道路」 */
        public String getLevel() {
            return level;
        }
    }

    /**
     * 计算两点之间的骑行距离（米）（AK 未开 SN 校验时用这个）
     */
    public static Double getRidingDistance(String origin, String destination, String ak) {
        return getRidingDistance(origin, destination, ak, null);
    }

    /**
     * 计算两点之间的骑行距离（米）
     *
     * @param origin      起点 "经度,纬度"（地理编码返回的格式）
     * @param destination 终点 "经度,纬度"
     * @param ak          百度地图服务端 AK
     * @param sk          百度地图 SK（AK 开了 SN 校验时必填，没开可以传 null）
     * @return 距离（米），失败返回 null
     */
    public static Double getRidingDistance(String origin, String destination, String ak, String sk) {
        return requestDistance("骑行", RIDING_URL, origin, destination, ak, sk);
    }

    /**
     * 计算配送距离（米），逐级降级，保证只要解析出经纬度就能拿到距离：
     *   1. 骑行路线规划（最贴近外卖场景）
     *   2. 骑行失败时（跨城/距离太远百度不给骑行路线）→ 驾车路线规划
     *   3. 驾车也失败 → 用经纬度算直线距离兜底
     */
    public static Double getDistance(String origin, String destination, String ak, String sk) {
        Double distance = requestDistance("骑行", RIDING_URL, origin, destination, ak, sk);
        if (distance != null) {
            return distance;
        }
        log.warn("百度地图-骑行路线规划失败（跨城或距离太远时很常见），改用驾车路线规划");
        distance = requestDistance("驾车", DRIVING_URL, origin, destination, ak, sk);
        if (distance != null) {
            return distance;
        }
        log.warn("百度地图-驾车路线规划也失败，改用经纬度直线距离兜底");
        return straightLineDistance(origin, destination);
    }

    private static Double requestDistance(String type, String url, String origin, String destination, String ak, String sk) {
        if (origin == null || destination == null) {
            return null;
        }
        Map<String, String> params = new HashMap<>();
        // 注意：路线规划接口要求的顺序是「纬度,经度」，与地理编码返回值相反，所以要转换
        params.put("origin", toLatLng(origin));
        params.put("destination", toLatLng(destination));
        if (RIDING_URL.equals(url)) {
            params.put("riding_type", "1");
        }

        JSONObject result = request(url, params, ak, sk);
        if (result == null) {
            return null;
        }
        if (result.getIntValue("status") != 0) {
            log.warn("百度地图-{}路线规划失败，status={}，message={}",
                    type, result.getIntValue("status"), result.getString("message"));
            return null;
        }
        try {
            JSONArray routes = result.getJSONObject("result").getJSONArray("routes");
            if (routes == null || routes.isEmpty()) {
                log.warn("百度地图-没有规划出{}路线", type);
                return null;
            }
            return routes.getJSONObject(0).getDouble("distance");
        } catch (Exception e) {
            log.warn("百度地图-{}路线距离解析失败", type, e);
            return null;
        }
    }

    /**
     * 两点直线距离（Haversine 公式），输入格式「经度,纬度」，返回米
     * 只在骑行、驾车都算不出距离时兜底，够用来判断「跨省地址」这种明显超范围的情况
     */
    public static Double straightLineDistance(String lngLat1, String lngLat2) {
        if (lngLat1 == null || lngLat2 == null) {
            return null;
        }
        try {
            String[] a = lngLat1.split(",");
            String[] c = lngLat2.split(",");
            double lng1 = Double.parseDouble(a[0].trim());
            double lat1 = Double.parseDouble(a[1].trim());
            double lng2 = Double.parseDouble(c[0].trim());
            double lat2 = Double.parseDouble(c[1].trim());
            double earthRadius = 6371000D;
            double radLat1 = Math.toRadians(lat1);
            double radLat2 = Math.toRadians(lat2);
            double dLat = radLat2 - radLat1;
            double dLng = Math.toRadians(lng2 - lng1);
            double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                    + Math.cos(radLat1) * Math.cos(radLat2) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
            return 2 * earthRadius * Math.asin(Math.sqrt(h));
        } catch (Exception e) {
            log.error("百度地图-直线距离计算失败，lngLat1={}，lngLat2={}", lngLat1, lngLat2, e);
            return null;
        }
    }

    /**
     * 组装参数、计算 sn（AK 开了 SN 校验时必须带）、发 GET 请求，返回解析后的 JSON
     * 百度对 sn 签名串有两种写法（是否带接口路径），这里会自动各试一次：
     *   1) MD5(排序后的请求参数串 + SK)
     *   2) MD5(接口路径 + "?" + 排序后的请求参数串 + SK)
     */
    private static JSONObject request(String baseUrl, Map<String, String> params, String ak, String sk) {
        if (ak == null || ak.trim().isEmpty()) {
            log.error("百度地图 AK 未配置（sky.shop.ak）");
            return null;
        }
        JSONObject result = doRequest(baseUrl, params, ak, sk, false);
        if (result != null && result.getIntValue("status") == 211 && hasSk(sk)) {
            log.warn("百度地图 sn 校验未通过，改用「带接口路径」的签名规则重试一次");
            JSONObject retry = doRequest(baseUrl, params, ak, sk, true);
            if (retry != null && retry.getIntValue("status") == 211) {
                log.error("百度地图返回 211（APP SN校验失败）：AK 与 SK 不匹配。请到控制台「我的应用 → 修改」核对 SK，"
                        + "或者把校验方式改成 IP 白名单（此时 sky.shop.sk 留空即可）");
            }
            return retry;
        }
        return result;
    }

    private static JSONObject doRequest(String baseUrl, Map<String, String> params, String ak, String sk, boolean withPath) {
        Map<String, String> all = new HashMap<>(params);
        all.put("ak", ak.trim());

        // key 排序，保证签名用的参数顺序和实际发出的参数顺序完全一致
        List<String> keys = new ArrayList<>(all.keySet());
        Collections.sort(keys);

        StringBuilder raw = new StringBuilder();
        StringBuilder encoded = new StringBuilder();
        for (String key : keys) {
            String value = all.get(key);
            if (raw.length() > 0) {
                raw.append('&');
                encoded.append('&');
            }
            raw.append(key).append('=').append(value);
            encoded.append(key).append('=').append(encode(value));
        }

        if (hasSk(sk)) {
            String signBase = withPath ? URI.create(baseUrl).getPath() + "?" + raw : raw.toString();
            encoded.append("&sn=").append(md5(signBase + sk.trim()));
        }

        String json = httpGet(baseUrl + "?" + encoded);
        if (json == null) {
            return null;
        }
        try {
            JSONObject result = JSONObject.parseObject(json);
            if (result != null && result.getIntValue("status") == 211 && !hasSk(sk)) {
                log.error("百度地图返回 211（APP SN校验失败）：这个 AK 开启了 SN 校验，请在 sky.shop.sk 里填写它对应的 SK，"
                        + "或者到控制台把校验方式改成 IP 白名单");
            }
            return result;
        } catch (Exception e) {
            log.error("百度地图-响应解析异常，响应={}", json, e);
            return null;
        }
    }

    /** SK 是真实配置时才参与签名（空值、占位符都当作没配） */
    private static boolean hasSk(String sk) {
        return sk != null && !sk.trim().isEmpty() && !sk.contains("请填写");
    }

    private static String httpGet(String url) {
        try (CloseableHttpClient httpClient = HttpClients.createDefault();
             CloseableHttpResponse response = httpClient.execute(new HttpGet(URI.create(url)))) {
            int statusCode = response.getStatusLine().getStatusCode();
            if (statusCode == 200) {
                return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            }
            log.error("百度地图接口 HTTP 状态码异常：{}", statusCode);
        } catch (Exception e) {
            log.error("百度地图接口调用异常", e);
        }
        return null;
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private static String md5(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("计算百度地图 sn 失败", e);
        }
    }

    /**
     * "经度,纬度" -> "纬度,经度"
     */
    private static String toLatLng(String lngLat) {
        String[] arr = lngLat.split(",");
        return arr.length == 2 ? arr[1] + "," + arr[0] : lngLat;
    }
}