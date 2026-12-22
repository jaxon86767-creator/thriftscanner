import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ThriftScanServer {
    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
    private static final Path ROOT_DIR = Paths.get(".").toAbsolutePath().normalize();
    private static final Path DATA_DIR = ROOT_DIR.resolve("data");
    private static final Path SQLITE_DB_PATH = DATA_DIR.resolve("thriftscan.db");

    private static final long COMP_TTL_MS = 7L * 24L * 60L * 60L * 1000L; // 7-day TTL
    private static final int MIN_FRESH_COMPS_THRESHOLD = 5;
    private static final String SOLDCOMPS_SCRAPE_URL = "https://api.sold-comps.com/v1/scrape";
    private static final Set<String> SUPPORTED_PLATFORMS = Set.of("ebay", "poshmark", "depop", "mercari", "grailed");
    private static final Set<String> FILLER_WORDS = Set.of(
            "vintage", "vtg", "mens", "men", "womens", "women", "unisex", "used", "new",
            "pre-owned", "preowned", "shirt", "t-shirt", "tshirt", "tee", "top", "item",
            "garment", "clothing", "apparel", "lot", "with", "and", "the", "for", "size"
    );

    private static final Pattern RN_PATTERN = Pattern.compile("\\bRN\\s*#?\\s*(\\d{4,7})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIZE_PATTERN = Pattern.compile("\\b(XXS|XS|XXL|XXXL|2XL|3XL|4XL|XL|S|M|L|Small|Medium|Large)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ERA_PATTERN = Pattern.compile("\\b(70s|80s|90s|Y2K|2000s|00s|199\\d|198\\d|201\\d|Modern)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern STITCH_PATTERN = Pattern.compile("\\b(single\\s*stitch|double\\s*stitch|chain\\s*stitch)\\b", Pattern.CASE_INSENSITIVE);

    private static String cachedEbayToken = null;
    private static long cachedEbayTokenExpiry = 0L;
    private static CompsDao compsDb;

    public static void main(String[] args) throws Exception {
        compsDb = openDatabase();
        System.out.println("ThriftScan Pro DB initialized: mode=" + compsDb.mode() + " path=" + compsDb.location());

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);

        server.createContext("/api/health", ThriftScanServer::handleHealth);
        server.createContext("/api/calc", ThriftScanServer::handleCalc);
        server.createContext("/api/ebay/search", ThriftScanServer::handleEbaySearch);
        server.createContext("/api/ebay/search-by-image", ThriftScanServer::handleEbaySearchByImage);
        server.createContext("/api/ebay/sold", ThriftScanServer::handleSoldComps);
        server.createContext("/api/comps/all", ThriftScanServer::handleSoldComps);
        server.createContext("/api/proxy-image", ThriftScanServer::handleProxyImage);
        server.createContext("/api/sales", ThriftScanServer::handleSales);
        server.createContext("/api/db/stats", ThriftScanServer::handleDbStats);
        server.createContext("/", ThriftScanServer::handleStaticFile);

        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("ThriftScan Pro server running on http://localhost:" + PORT);
    }

    private static CompsDao openDatabase() throws IOException {
        Files.createDirectories(DATA_DIR);
        boolean forceJsonl = "jsonl".equalsIgnoreCase(System.getenv("THRIFTSCAN_DB_MODE"));
        if (!forceJsonl) {
            try {
                Class.forName("org.sqlite.JDBC");
                return new SqliteCompsDao(SQLITE_DB_PATH);
            } catch (ClassNotFoundException | SQLException ex) {
                System.out.println("SQLite JDBC driver not found (" + ex.getMessage()
                        + "); falling back to zero-dependency JSON-Lines store.");
            }
        }
        return new JsonlCompsDao(DATA_DIR);
    }

    // -------------------------------------------------------------------------
    // HTTP Handlers
    // -------------------------------------------------------------------------

    private static void handleHealth(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        String clientId = System.getenv("EBAY_CLIENT_ID");
        String clientSecret = System.getenv("EBAY_CLIENT_SECRET");
        String soldCompsKey = System.getenv("SOLDCOMPS_API_KEY");
        boolean ebayReady = isNonBlank(clientId) && isNonBlank(clientSecret);
        boolean soldCompsReady = isNonBlank(soldCompsKey);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("ebayConfigured", ebayReady);
        resp.put("soldCompsConfigured", soldCompsReady);
        resp.put("dbMode", compsDb.mode());
        resp.put("dbPath", compsDb.location());
        sendJson(exchange, 200, MiniJson.stringify(resp));
    }

    private static void handleCalc(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        String body = readBody(exchange.getRequestBody());
        Map<String, Object> req = parseJsonObject(body);
        double buyCost = asDouble(req.get("buyCost"), 0.0);
        double salePrice = asDouble(req.get("salePrice"), 0.0);
        double shippingCost = asDouble(req.get("shippingCost"), 0.0);
        double feeRate = asDouble(req.get("feeRate"), 0.136);
        double targetProfit = asDouble(req.get("targetProfit"), 25.0);

        double fixedFee = salePrice > 10.0 ? 0.40 : (salePrice > 0.0 ? 0.30 : 0.0);
        double fees = salePrice > 0.0 ? (salePrice * feeRate) + fixedFee : 0.0;
        double netProfit = salePrice - fees - buyCost - shippingCost;
        double maxBuyPrice = Math.max(0.0, salePrice - fees - shippingCost - targetProfit);
        double roiPct = buyCost > 0.0 ? (netProfit / buyCost) * 100.0 : 0.0;

        String json = String.format(
                Locale.US,
                "{\"netProfit\":%.2f,\"maxBuyPrice\":%.2f,\"roiPct\":%.2f}",
                netProfit, maxBuyPrice, roiPct
        );
        sendJson(exchange, 200, json);
    }

    private static void handleEbaySearch(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        String rawQuery = exchange.getRequestURI().getRawQuery();
        String q = extractQueryParam(rawQuery, "q");
        if (!isNonBlank(q)) {
            sendJson(exchange, 400, "{\"error\":\"Missing q parameter\"}");
            return;
        }
        try {
            String ebayJson = searchEbayBrowse(q.trim());
            sendJson(exchange, 200, ebayJson);
        } catch (Exception ex) {
            sendJson(exchange, 502, "{\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
        }
    }

    private static void handleEbaySearchByImage(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        String body = readBody(exchange.getRequestBody());
        Map<String, Object> req = parseJsonObject(body);
        String base64Img = asString(req.get("imageBase64"), "");
        if (!isNonBlank(base64Img)) {
            sendJson(exchange, 400, "{\"error\":\"Missing imageBase64\"}");
            return;
        }
        try {
            String ebayJson = searchEbayByImage(base64Img.trim());
            sendJson(exchange, 200, ebayJson);
        } catch (Exception ex) {
            sendJson(exchange, 502, "{\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
        }
    }

    /**
     * Unified read-through cache endpoint for both /api/ebay/sold and /api/comps/all.
     * Protects SoldComps API credits by serving fresh local comps when >= 5 exist,
     * unless ?refresh=1 is explicitly requested.
     */
    private static void handleSoldComps(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }

        String rawQuery = exchange.getRequestURI().getRawQuery();
        String q = extractQueryParam(rawQuery, "q");
        if (!isNonBlank(q)) {
            q = extractQueryParam(rawQuery, "keyword");
        }
        if (!isNonBlank(q)) {
            sendJson(exchange, 400, "{\"error\":\"Missing q parameter\"}");
            return;
        }
        q = q.trim();
        String normalizedQuery = normalizeQuery(q);
        String brand = trimToNull(extractQueryParam(rawQuery, "brand"));
        String category = trimToNull(extractQueryParam(rawQuery, "category"));
        String eraTag = trimToNull(extractQueryParam(rawQuery, "era"));
        String rnCode = trimToNull(extractQueryParam(rawQuery, "rn"));
        if (rnCode == null) {
            rnCode = extractRnCode(q);
        }
        if (eraTag == null) {
            eraTag = extractEraTag(q);
        }
        String refreshParam = extractQueryParam(rawQuery, "refresh");
        boolean forceRefresh = "1".equals(refreshParam) || "true".equalsIgnoreCase(refreshParam);

        long now = System.currentTimeMillis();
        List<SoldCompRecord> cachedComps = compsDb.findFreshComps(normalizedQuery, brand, category, eraTag, rnCode, now);
        boolean usedLiveApi = false;
        int newlySavedCount = 0;
        String liveWarning = null;
        String soldCompsKey = System.getenv("SOLDCOMPS_API_KEY");
        boolean soldCompsConfigured = isNonBlank(soldCompsKey);

        boolean shouldCallLive = forceRefresh || cachedComps.size() < MIN_FRESH_COMPS_THRESHOLD;
        if (shouldCallLive) {
            if (soldCompsConfigured) {
                try {
                    List<SoldCompRecord> liveComps = fetchLiveSoldComps(q, normalizedQuery, brand, category, eraTag, rnCode, soldCompsKey.trim(), now);
                    usedLiveApi = true;
                    if (!liveComps.isEmpty()) {
                        newlySavedCount = compsDb.upsertComps(liveComps);
                    }
                    cachedComps = compsDb.findFreshComps(normalizedQuery, brand, category, eraTag, rnCode, now);
                    // Fallback: if live items didn't match strict tokens, include what live just returned
                    if (cachedComps.isEmpty() && !liveComps.isEmpty()) {
                        cachedComps = liveComps;
                    }
                } catch (Exception ex) {
                    liveWarning = ex.getMessage();
                    System.err.println("SoldComps live fetch failed for '" + q + "': " + ex.getMessage());
                }
            } else {
                liveWarning = "SOLDCOMPS_API_KEY is not configured; returning local cache only.";
            }
        }

        // Sort newest sold_at first, then fetched_at desc
        cachedComps.sort((a, b) -> {
            String sa = a.soldAt != null ? a.soldAt : "";
            String sb = b.soldAt != null ? b.soldAt : "";
            int cmp = sb.compareTo(sa);
            return cmp != 0 ? cmp : Long.compare(b.fetchedAt, a.fetchedAt);
        });

        List<SaleRecord> matchingSales = compsDb.listSales(normalizedQuery, brand, 25);
        PricingStats stats = computePricingStats(cachedComps, matchingSales);

        String sourceLabel;
        if (matchingSales.size() >= 3 && stats.mySalesMedian > 0) {
            sourceLabel = "my_sales";
        } else if (usedLiveApi && newlySavedCount > 0) {
            sourceLabel = "live_and_saved";
        } else if (!cachedComps.isEmpty()) {
            sourceLabel = "cache";
        } else if (usedLiveApi) {
            sourceLabel = "live_empty";
        } else {
            sourceLabel = "empty";
        }

        List<Map<String, Object>> itemsOut = new ArrayList<>();
        int limit = Math.min(30, cachedComps.size());
        for (int i = 0; i < limit; i++) {
            itemsOut.add(cachedComps.get(i).toJsonMap());
        }

        List<Map<String, Object>> salesOut = new ArrayList<>();
        int sLimit = Math.min(10, matchingSales.size());
        for (int i = 0; i < sLimit; i++) {
            salesOut.add(matchingSales.get(i).toJsonMap());
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("query", q);
        resp.put("normalizedQuery", normalizedQuery);
        resp.put("source", sourceLabel);
        resp.put("cacheHit", !usedLiveApi && !cachedComps.isEmpty());
        resp.put("usedLiveApi", usedLiveApi);
        resp.put("soldCompsConfigured", soldCompsConfigured);
        resp.put("freshCompsCount", cachedComps.size());
        resp.put("newSavedCount", newlySavedCount);
        resp.put("ttlDays", 7);
        resp.put("dbMode", compsDb.mode());

        // Core IQR-trimmed stats requested by client
        resp.put("medianSoldPrice", round2(stats.medianSoldPrice));
        resp.put("p25Price", round2(stats.p25Price));
        resp.put("p75Price", round2(stats.p75Price));
        resp.put("averageSoldPrice", round2(stats.averageSoldPrice));
        resp.put("rawCount", stats.rawCount);
        resp.put("sampleSize", stats.sampleSize);
        resp.put("outliersRemoved", stats.outliersRemoved);
        resp.put("mySalesMedian", round2(stats.mySalesMedian));
        resp.put("mySalesCount", stats.mySalesCount);
        resp.put("recommendedPrice", round2(
                stats.mySalesCount >= 3 && stats.mySalesMedian > 0
                        ? stats.mySalesMedian
                        : stats.medianSoldPrice
        ));
        resp.put("platformBreakdown", stats.platformBreakdown);

        if (liveWarning != null) {
            resp.put("warning", liveWarning);
        }
        resp.put("items", itemsOut);
        resp.put("mySales", salesOut);

        sendJson(exchange, 200, MiniJson.stringify(resp));
    }

    private static void handleSales(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        if ("GET".equals(method)) {
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String q = extractQueryParam(rawQuery, "q");
            String brand = trimToNull(extractQueryParam(rawQuery, "brand"));
            int limit = 100;
            String limitStr = extractQueryParam(rawQuery, "limit");
            if (isNonBlank(limitStr)) {
                try {
                    limit = Math.max(1, Math.min(500, Integer.parseInt(limitStr.trim())));
                } catch (NumberFormatException ignored) {
                }
            }
            String normQ = isNonBlank(q) ? normalizeQuery(q) : null;
            List<SaleRecord> sales = compsDb.listSales(normQ, brand, limit);
            List<Map<String, Object>> salesJson = new ArrayList<>();
            long totalRevCents = 0L;
            long totalNetCents = 0L;
            long daysSum = 0L;
            int daysCount = 0;

            for (SaleRecord s : sales) {
                salesJson.add(s.toJsonMap());
                totalRevCents += s.grossSaleCents;
                totalNetCents += s.netProfitCents;
                if (s.daysToSell != null && s.daysToSell >= 0) {
                    daysSum += s.daysToSell;
                    daysCount++;
                }
            }

            Map<String, Object> totals = new LinkedHashMap<>();
            totals.put("revenue", round2(totalRevCents / 100.0));
            totals.put("netProfit", round2(totalNetCents / 100.0));
            totals.put("avgDaysToSell", daysCount > 0 ? round2((double) daysSum / daysCount) : null);

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", true);
            resp.put("dbMode", compsDb.mode());
            resp.put("count", sales.size());
            resp.put("totals", totals);
            resp.put("sales", salesJson);
            sendJson(exchange, 200, MiniJson.stringify(resp));
            return;
        }

        if ("POST".equals(method)) {
            String body = readBody(exchange.getRequestBody());
            Map<String, Object> req = parseJsonObject(body);

            String platform = normalizePlatform(asString(req.get("platform"), "ebay"));
            String title = asString(req.get("title"), "").trim();
            if (title.isEmpty()) {
                sendJson(exchange, 400, "{\"error\":\"Missing title\"}");
                return;
            }
            String brand = trimToNull(asString(req.get("brand"), null));
            if (brand == null) brand = inferBrand(title);
            String eraTag = trimToNull(asString(req.get("eraTag"), asString(req.get("era_tag"), null)));
            if (eraTag == null) eraTag = extractEraTag(title);

            long buyCostCents = readMoneyCents(req, "buy_cost_cents", "buyCost");
            long grossSaleCents = readMoneyCents(req, "gross_sale_cents", "grossSale", "salePrice", "soldPrice");
            long feesCents = readMoneyCents(req, "platform_fees_cents", "platformFees", "fees");
            long shippingCents = readMoneyCents(req, "shipping_cost_cents", "shippingCost", "shipping");

            if (grossSaleCents <= 0) {
                sendJson(exchange, 400, "{\"error\":\"Sold price must be greater than 0\"}");
                return;
            }

            long netProfitCents;
            if (req.containsKey("net_profit_cents") && req.get("net_profit_cents") != null) {
                netProfitCents = Math.round(asDouble(req.get("net_profit_cents"), 0.0));
            } else if (req.containsKey("netProfit") && req.get("netProfit") != null) {
                netProfitCents = Math.round(asDouble(req.get("netProfit"), 0.0) * 100.0);
            } else {
                netProfitCents = grossSaleCents - feesCents - buyCostCents - shippingCents;
            }

            Integer daysToSell = null;
            Object rawDays = req.containsKey("days_to_sell") ? req.get("days_to_sell") : req.get("daysToSell");
            if (rawDays != null && !String.valueOf(rawDays).isBlank()) {
                daysToSell = Math.max(0, (int) Math.round(asDouble(rawDays, 0.0)));
            }

            Long compId = null;
            Object rawCompId = req.containsKey("comp_id") ? req.get("comp_id") : req.get("compId");
            if (rawCompId != null && !String.valueOf(rawCompId).isBlank()) {
                compId = Math.round(asDouble(rawCompId, 0.0));
                if (compId <= 0) compId = null;
            }

            String soldAt = trimToNull(asString(req.get("sold_at"), asString(req.get("soldAt"), null)));
            if (soldAt == null) {
                soldAt = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_LOCAL_DATE);
            }

            SaleRecord record = new SaleRecord(
                    0L, compId, platform, title, brand, eraTag,
                    buyCostCents, grossSaleCents, feesCents, shippingCents,
                    netProfitCents, daysToSell, soldAt
            );
            SaleRecord saved = compsDb.insertSale(record);
            DbStats stats = compsDb.getStats(System.currentTimeMillis());

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", true);
            resp.put("dbMode", compsDb.mode());
            resp.put("sale", saved.toJsonMap());
            resp.put("stats", stats.toJsonMap());
            sendJson(exchange, 201, MiniJson.stringify(resp));
            return;
        }

        sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
    }

    private static void handleDbStats(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            return;
        }
        DbStats stats = compsDb.getStats(System.currentTimeMillis());
        Map<String, Object> resp = stats.toJsonMap();
        resp.put("ok", true);
        sendJson(exchange, 200, MiniJson.stringify(resp));
    }

    private static void handleProxyImage(HttpExchange exchange) throws IOException {
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendCorsPreflight(exchange);
            return;
        }
        String rawQuery = exchange.getRequestURI().getRawQuery();
        String targetUrlStr = extractQueryParam(rawQuery, "url");
        if (!isNonBlank(targetUrlStr)) {
            sendJson(exchange, 400, "{\"error\":\"Missing url parameter\"}");
            return;
        }
        try {
            URI uri = URI.create(targetUrlStr.trim());
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            if (!"https".equals(scheme) && !"http".equals(scheme)) {
                sendJson(exchange, 400, "{\"error\":\"Only http/https URLs are allowed\"}");
                return;
            }
            String host = uri.getHost();
            if (!isNonBlank(host)) {
                sendJson(exchange, 400, "{\"error\":\"Invalid URL host\"}");
                return;
            }
            InetAddress addr = InetAddress.getByName(host);
            if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress() || addr.isAnyLocalAddress()) {
                sendJson(exchange, 403, "{\"error\":\"Blocked private/local host\"}");
                return;
            }

            HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(10000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "ThriftScanPro/1.0");
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                if (isNonBlank(loc)) {
                    URI redir = uri.resolve(loc);
                    String rScheme = redir.getScheme() != null ? redir.getScheme().toLowerCase(Locale.ROOT) : "";
                    if (!"https".equals(rScheme) && !"http".equals(rScheme)) {
                        sendJson(exchange, 400, "{\"error\":\"Invalid redirect scheme\"}");
                        return;
                    }
                    InetAddress rAddr = InetAddress.getByName(redir.getHost());
                    if (rAddr.isLoopbackAddress() || rAddr.isSiteLocalAddress() || rAddr.isLinkLocalAddress() || rAddr.isAnyLocalAddress()) {
                        sendJson(exchange, 403, "{\"error\":\"Blocked redirect host\"}");
                        return;
                    }
                    conn = (HttpURLConnection) redir.toURL().openConnection();
                    conn.setConnectTimeout(7000);
                    conn.setReadTimeout(10000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "ThriftScanPro/1.0");
                    code = conn.getResponseCode();
                }
            }
            if (code < 200 || code >= 300) {
                sendJson(exchange, 502, "{\"error\":\"Upstream image HTTP " + code + "\"}");
                return;
            }
            String contentType = conn.getContentType();
            if (contentType == null || contentType.isBlank()) {
                contentType = "image/jpeg";
            }
            if (!contentType.toLowerCase(Locale.ROOT).startsWith("image/")) {
                sendJson(exchange, 415, "{\"error\":\"Upstream resource is not an image\"}");
                return;
            }
            byte[] bytes;
            try (InputStream is = conn.getInputStream()) {
                bytes = is.readAllBytes();
            }
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } catch (Exception ex) {
            sendJson(exchange, 502, "{\"error\":\"" + escapeJson(ex.getMessage()) + "\"}");
        }
    }

    private static void handleStaticFile(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path == null || path.equals("/")) {
            path = "/index.html";
        }
        // Prevent serving local database files directly via HTTP static handler
        if (path.startsWith("/data/") || path.equals("/data")) {
            sendText(exchange, 403, "text/plain; charset=utf-8", "Forbidden");
            return;
        }
        Path resolved = ROOT_DIR.resolve(path.substring(1)).normalize();
        if (!resolved.startsWith(ROOT_DIR) || !Files.exists(resolved) || Files.isDirectory(resolved)) {
            sendText(exchange, 404, "text/plain; charset=utf-8", "Not found");
            return;
        }
        byte[] bytes = Files.readAllBytes(resolved);
        String contentType = detectContentType(resolved.getFileName().toString());
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String detectContentType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    // -------------------------------------------------------------------------
    // External API Clients: eBay Browse & SoldComps
    // -------------------------------------------------------------------------

    private static List<SoldCompRecord> fetchLiveSoldComps(
            String rawQuery,
            String normalizedQuery,
            String brandHint,
            String categoryHint,
            String eraHint,
            String rnHint,
            String apiKey,
            long nowMs
    ) throws IOException {
        String endpoint = SOLDCOMPS_SCRAPE_URL
                + "?keyword=" + URLEncoder.encode(rawQuery, StandardCharsets.UTF_8)
                + "&ebaySite=ebay.com&count=60";

        URL url = URI.create(endpoint).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(25000);
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "ThriftScanPro/1.0");

        int status = conn.getResponseCode();
        String resp = readStream(status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (status < 200 || status >= 300) {
            throw new IOException("SoldComps HTTP " + status + ": " + truncate(resp, 240));
        }

        Object parsed = MiniJson.parse(resp);
        List<?> itemsList = null;
        if (parsed instanceof Map<?, ?> map) {
            Object rawItems = map.get("items");
            if (rawItems instanceof List<?> list) {
                itemsList = list;
            } else if (map.get("data") instanceof Map<?, ?> dMap && dMap.get("items") instanceof List<?> list2) {
                itemsList = list2;
            } else if (map.get("results") instanceof List<?> list3) {
                itemsList = list3;
            }
        } else if (parsed instanceof List<?> list) {
            itemsList = list;
        }

        if (itemsList == null || itemsList.isEmpty()) {
            return Collections.emptyList();
        }

        long expiresAt = nowMs + COMP_TTL_MS;
        List<SoldCompRecord> out = new ArrayList<>();
        for (Object obj : itemsList) {
            if (!(obj instanceof Map<?, ?> item)) continue;

            String title = firstNonBlank(asString(item.get("title"), null), rawQuery);
            String externalId = firstNonBlank(
                    asString(item.get("itemId"), null),
                    asString(item.get("external_id"), null),
                    asString(item.get("id"), null)
            );
            String itemUrl = firstNonBlank(asString(item.get("url"), null), asString(item.get("itemUrl"), ""));
            if (!isNonBlank(externalId)) {
                externalId = Integer.toHexString((title + "|" + itemUrl + "|" + asString(item.get("endedAt"), "")).hashCode());
            }

            long soldPriceCents = parsePriceToCents(item.get("soldPrice"));
            if (soldPriceCents <= 0) soldPriceCents = parsePriceToCents(item.get("price"));
            if (soldPriceCents <= 0) soldPriceCents = parsePriceToCents(item.get("totalPrice"));
            if (soldPriceCents <= 0) continue;

            long shippingCents = Math.max(0L, parsePriceToCents(item.get("shippingPrice")));
            String platform = normalizePlatform(firstNonBlank(asString(item.get("platform"), null), "ebay"));
            String condition = trimToNull(asString(item.get("condition"), null));
            String soldAt = firstNonBlank(
                    asString(item.get("endedAt"), null),
                    asString(item.get("soldDate"), null),
                    asString(item.get("soldAt"), null),
                    LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_LOCAL_DATE)
            );

            boolean bestOffer = Boolean.TRUE.equals(item.get("bestOfferAccepted"));
            String buyingFormat = asString(item.get("buyingFormat"), "");
            String priceType = bestOffer ? "best_offer"
                    : ("auction".equalsIgnoreCase(buyingFormat) ? "auction" : "sold");

            String itemBrand = firstNonBlank(brandHint, inferBrand(title));
            String itemEra = firstNonBlank(eraHint, extractEraTag(title));
            String itemRn = firstNonBlank(rnHint, extractRnCode(title));
            String itemSize = extractSizeLabel(title);
            String itemStitch = extractStitchType(title);

            out.add(new SoldCompRecord(
                    0L,
                    platform,
                    externalId,
                    title,
                    normalizedQuery,
                    itemBrand,
                    categoryHint,
                    itemSize,
                    condition,
                    itemEra,
                    itemRn,
                    itemStitch,
                    soldPriceCents,
                    shippingCents,
                    priceType,
                    soldAt,
                    "soldcomps",
                    nowMs,
                    expiresAt,
                    itemUrl
            ));
        }
        return out;
    }

    private static synchronized String getEbayAppToken() throws IOException {
        long now = System.currentTimeMillis();
        if (cachedEbayToken != null && now < cachedEbayTokenExpiry - 60_000L) {
            return cachedEbayToken;
        }
        String clientId = System.getenv("EBAY_CLIENT_ID");
        String clientSecret = System.getenv("EBAY_CLIENT_SECRET");
        if (!isNonBlank(clientId) || !isNonBlank(clientSecret)) {
            throw new IOException("EBAY_CLIENT_ID or EBAY_CLIENT_SECRET environment variable is not set");
        }

        String basicAuth = java.util.Base64.getEncoder()
                .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        String form = "grant_type=client_credentials&scope=" +
                URLEncoder.encode("https://api.ebay.com/oauth/api_scope", StandardCharsets.UTF_8);

        URL url = URI.create("https://api.ebay.com/identity/v1/oauth2/token").toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Basic " + basicAuth);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");

        try (OutputStream os = conn.getOutputStream()) {
            os.write(form.getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new IOException("eBay OAuth HTTP " + code + ": " + resp);
        }

        Map<String, Object> map = parseJsonObject(resp);
        String token = asString(map.get("access_token"), null);
        if (!isNonBlank(token)) {
            throw new IOException("No access_token in eBay OAuth response");
        }
        long expiresInSec = Math.round(asDouble(map.get("expires_in"), 7200.0));
        cachedEbayToken = token;
        cachedEbayTokenExpiry = now + (expiresInSec * 1000L);
        return cachedEbayToken;
    }

    private static String searchEbayBrowse(String query) throws IOException {
        String token = getEbayAppToken();
        String endpoint = "https://api.ebay.com/buy/browse/v1/item_summary/search?q=" +
                URLEncoder.encode(query, StandardCharsets.UTF_8) + "&limit=10";

        URL url = URI.create(endpoint).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-EBAY-C-MARKETPLACE-ID", "EBAY_US");

        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new IOException("eBay Browse HTTP " + code + ": " + resp);
        }
        return resp;
    }

    private static String searchEbayByImage(String base64Image) throws IOException {
        String token = getEbayAppToken();
        String endpoint = "https://api.ebay.com/buy/browse/v1/item_summary/search_by_image?limit=10";
        String payload = "{\"image\":\"" + escapeJson(base64Image) + "\"}";

        URL url = URI.create(endpoint).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-EBAY-C-MARKETPLACE-ID", "EBAY_US");
        conn.setRequestProperty("Content-Type", "application/json");

        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new IOException("eBay searchByImage HTTP " + code + ": " + resp);
        }
        return resp;
    }

    // -------------------------------------------------------------------------
    // IQR Outlier-Trimmed Pricing Stats
    // -------------------------------------------------------------------------

    private static PricingStats computePricingStats(List<SoldCompRecord> comps, List<SaleRecord> mySales) {
        PricingStats stats = new PricingStats();
        stats.rawCount = comps.size();

        List<Double> landedPrices = new ArrayList<>();
        Map<String, List<Double>> byPlatform = new LinkedHashMap<>();

        for (SoldCompRecord c : comps) {
            double total = (c.soldPriceCents + Math.max(0L, c.shippingCents)) / 100.0;
            if (total <= 0) continue;
            landedPrices.add(total);
            byPlatform.computeIfAbsent(c.platform, k -> new ArrayList<>()).add(total);
        }

        Collections.sort(landedPrices);
        List<Double> trimmed = trimOutliersIqr(landedPrices);
        stats.sampleSize = trimmed.size();
        stats.outliersRemoved = Math.max(0, landedPrices.size() - trimmed.size());

        if (!trimmed.isEmpty()) {
            stats.medianSoldPrice = percentile(trimmed, 0.50);
            stats.p25Price = percentile(trimmed, 0.25);
            stats.p75Price = percentile(trimmed, 0.75);
            double sum = 0.0;
            for (double v : trimmed) sum += v;
            stats.averageSoldPrice = sum / trimmed.size();
        }

        for (Map.Entry<String, List<Double>> entry : byPlatform.entrySet()) {
            List<Double> vals = entry.getValue();
            Collections.sort(vals);
            List<Double> pTrimmed = trimOutliersIqr(vals);
            double sum = 0.0;
            for (double v : pTrimmed) sum += v;
            Map<String, Object> pStats = new LinkedHashMap<>();
            pStats.put("count", vals.size());
            pStats.put("trimmedCount", pTrimmed.size());
            pStats.put("median", round2(percentile(pTrimmed, 0.50)));
            pStats.put("average", round2(pTrimmed.isEmpty() ? 0.0 : sum / pTrimmed.size()));
            stats.platformBreakdown.put(entry.getKey(), pStats);
        }

        if (mySales != null && !mySales.isEmpty()) {
            List<Double> myPrices = new ArrayList<>();
            for (SaleRecord s : mySales) {
                if (s.grossSaleCents > 0) myPrices.add(s.grossSaleCents / 100.0);
            }
            Collections.sort(myPrices);
            stats.mySalesCount = myPrices.size();
            if (!myPrices.isEmpty()) {
                stats.mySalesMedian = percentile(myPrices, 0.50);
            }
        }

        return stats;
    }

    private static List<Double> trimOutliersIqr(List<Double> sorted) {
        int n = sorted.size();
        if (n < 4) return new ArrayList<>(sorted);

        double q1 = percentile(sorted, 0.25);
        double q3 = percentile(sorted, 0.75);
        double iqr = q3 - q1;

        if (iqr > 0.0) {
            double lower = q1 - 1.5 * iqr;
            double upper = q3 + 1.5 * iqr;
            List<Double> filtered = new ArrayList<>(n);
            for (double v : sorted) {
                if (v >= lower && v <= upper) {
                    filtered.add(v);
                }
            }
            if (!filtered.isEmpty()) return filtered;
        }

        // Fallback: 10% trimmed slice when IQR is zero or degenerate
        if (n >= 10) {
            int cut = (int) Math.floor(n * 0.10);
            return new ArrayList<>(sorted.subList(cut, n - cut));
        }
        return new ArrayList<>(sorted);
    }

    private static double percentile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) return 0.0;
        if (sorted.size() == 1) return sorted.get(0);
        double pos = q * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        if (lo == hi) return sorted.get(lo);
        return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (pos - lo);
    }

    // -------------------------------------------------------------------------
    // Normalization & Heuristic Extraction Helpers
    // -------------------------------------------------------------------------

    private static String normalizeQuery(String text) {
        if (text == null) return "";
        String cleaned = text.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s-]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isEmpty()) return "";
        List<String> kept = new ArrayList<>();
        for (String tok : cleaned.split(" ")) {
            if (tok.isEmpty() || FILLER_WORDS.contains(tok)) continue;
            kept.add(tok);
            if (kept.size() >= 8) break;
        }
        if (kept.isEmpty()) {
            return cleaned;
        }
        return String.join(" ", kept);
    }

    private static List<String> tokenize(String text) {
        if (!isNonBlank(text)) return Collections.emptyList();
        String norm = normalizeQuery(text);
        List<String> out = new ArrayList<>();
        for (String tok : norm.split(" ")) {
            if (tok.length() >= 2 && !out.contains(tok)) out.add(tok);
        }
        return out;
    }

    private static String normalizePlatform(String raw) {
        if (!isNonBlank(raw)) return "ebay";
        String slug = raw.trim().toLowerCase(Locale.ROOT);
        if (SUPPORTED_PLATFORMS.contains(slug)) return slug;
        if (slug.contains("posh")) return "poshmark";
        if (slug.contains("depop")) return "depop";
        if (slug.contains("mercari")) return "mercari";
        if (slug.contains("grailed")) return "grailed";
        return "ebay";
    }

    private static String inferBrand(String text) {
        if (!isNonBlank(text)) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        String[][] brands = {
                {"nike", "Nike"}, {"adidas", "Adidas"}, {"carhartt", "Carhartt"},
                {"patagonia", "Patagonia"}, {"north face", "The North Face"}, {"ralph lauren", "Ralph Lauren"},
                {"polo", "Polo Ralph Lauren"}, {"levi", "Levi's"}, {"champion", "Champion"},
                {"stussy", "Stussy"}, {"supreme", "Supreme"}, {"harley", "Harley-Davidson"},
                {"dickies", "Dickies"}, {"wrangler", "Wrangler"}, {"lee ", "Lee"},
                {"russell", "Russell Athletic"}, {"starter", "Starter"}, {"reebok", "Reebok"},
                {"jordan", "Jordan"}, {"arc'teryx", "Arc'teryx"}, {"arcteryx", "Arc'teryx"},
                {"lululemon", "Lululemon"}, {"columbia", "Columbia"}, {"eddie bauer", "Eddie Bauer"},
                {"l.l. bean", "L.L.Bean"}, {"ll bean", "L.L.Bean"}, {"pendleton", "Pendleton"},
                {"fruit of the loom", "Fruit of the Loom"}, {"hanes", "Hanes"}, {"gildan", "Gildan"},
                {"gap", "Gap"}, {"under armour", "Under Armour"}, {"new balance", "New Balance"}
        };
        for (String[] pair : brands) {
            if (lower.contains(pair[0])) return pair[1];
        }
        return null;
    }

    private static String extractRnCode(String text) {
        if (!isNonBlank(text)) return null;
        Matcher m = RN_PATTERN.matcher(text);
        return m.find() ? "RN" + m.group(1) : null;
    }

    private static String extractEraTag(String text) {
        if (!isNonBlank(text)) return null;
        Matcher m = ERA_PATTERN.matcher(text);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }

    private static String extractSizeLabel(String text) {
        if (!isNonBlank(text)) return null;
        Matcher m = SIZE_PATTERN.matcher(text);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }

    private static String extractStitchType(String text) {
        if (!isNonBlank(text)) return null;
        Matcher m = STITCH_PATTERN.matcher(text);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    private static boolean compMatchesFilter(
            SoldCompRecord c,
            String normalizedQuery,
            List<String> queryTokens,
            String brand,
            String category,
            String eraTag,
            String rnCode
    ) {
        if (isNonBlank(rnCode) && isNonBlank(c.rnCode) && c.rnCode.equalsIgnoreCase(rnCode)) {
            return true;
        }
        if (isNonBlank(normalizedQuery) && normalizedQuery.equalsIgnoreCase(c.normalizedQuery)) {
            return true;
        }
        String haystack = (
                nullToEmpty(c.title) + " " +
                nullToEmpty(c.normalizedQuery) + " " +
                nullToEmpty(c.brand) + " " +
                nullToEmpty(c.category) + " " +
                nullToEmpty(c.eraTag) + " " +
                nullToEmpty(c.rnCode)
        ).toLowerCase(Locale.ROOT);

        if (isNonBlank(brand) && isNonBlank(eraTag)
                && isNonBlank(c.brand) && c.brand.equalsIgnoreCase(brand)
                && isNonBlank(c.eraTag) && c.eraTag.equalsIgnoreCase(eraTag)) {
            if (!isNonBlank(category) || (isNonBlank(c.category) && c.category.equalsIgnoreCase(category))) {
                return true;
            }
        }
        if (!queryTokens.isEmpty()) {
            int matched = 0;
            for (String tok : queryTokens) {
                if (haystack.contains(tok)) matched++;
            }
            if (queryTokens.size() == 1 && matched == 1) return true;
            if (queryTokens.size() >= 2 && matched >= Math.min(queryTokens.size(), Math.max(2, queryTokens.size() - 1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean saleMatchesFilter(SaleRecord s, String normalizedQuery, List<String> tokens, String brand) {
        if (!isNonBlank(normalizedQuery) && !isNonBlank(brand)) return true;
        String haystack = (nullToEmpty(s.title) + " " + nullToEmpty(s.brand) + " " + nullToEmpty(s.eraTag))
                .toLowerCase(Locale.ROOT);
        if (isNonBlank(brand) && isNonBlank(s.brand) && s.brand.equalsIgnoreCase(brand)) {
            if (tokens.isEmpty()) return true;
        }
        if (!tokens.isEmpty()) {
            int matched = 0;
            for (String tok : tokens) {
                if (haystack.contains(tok)) matched++;
            }
            return matched >= Math.min(tokens.size(), Math.max(1, (int) Math.ceil(tokens.size() * 0.6)));
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Data Models & CompsDatabase DAO (SQLite JDBC + JSON-Lines Fallback)
    // -------------------------------------------------------------------------

    static class SoldCompRecord {
        long id;
        String platform;
        String externalId;
        String title;
        String normalizedQuery;
        String brand;
        String category;
        String sizeLabel;
        String conditionLabel;
        String eraTag;
        String rnCode;
        String stitchType;
        long soldPriceCents;
        long shippingCents;
        String priceType;
        String soldAt;
        String sourceProvider;
        long fetchedAt;
        long expiresAt;
        String url;

        SoldCompRecord(
                long id, String platform, String externalId, String title, String normalizedQuery,
                String brand, String category, String sizeLabel, String conditionLabel, String eraTag,
                String rnCode, String stitchType, long soldPriceCents, long shippingCents,
                String priceType, String soldAt, String sourceProvider, long fetchedAt, long expiresAt, String url
        ) {
            this.id = id;
            this.platform = normalizePlatform(platform);
            this.externalId = externalId;
            this.title = title;
            this.normalizedQuery = normalizedQuery;
            this.brand = brand;
            this.category = category;
            this.sizeLabel = sizeLabel;
            this.conditionLabel = conditionLabel;
            this.eraTag = eraTag;
            this.rnCode = rnCode;
            this.stitchType = stitchType;
            this.soldPriceCents = soldPriceCents;
            this.shippingCents = shippingCents;
            this.priceType = priceType != null ? priceType : "sold";
            this.soldAt = soldAt;
            this.sourceProvider = sourceProvider != null ? sourceProvider : "soldcomps";
            this.fetchedAt = fetchedAt;
            this.expiresAt = expiresAt;
            this.url = url != null ? url : "";
        }

        String uniqueKey() {
            return platform + "|" + externalId;
        }

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("platform", platform);
            m.put("externalId", externalId);
            m.put("title", title);
            m.put("normalizedQuery", normalizedQuery);
            m.put("brand", brand);
            m.put("category", category);
            m.put("sizeLabel", sizeLabel);
            m.put("conditionLabel", conditionLabel);
            m.put("eraTag", eraTag);
            m.put("rnCode", rnCode);
            m.put("stitchType", stitchType);
            m.put("soldPriceCents", soldPriceCents);
            m.put("shippingCents", shippingCents);
            m.put("soldPrice", round2(soldPriceCents / 100.0));
            m.put("shippingPrice", round2(shippingCents / 100.0));
            m.put("totalPrice", round2((soldPriceCents + Math.max(0L, shippingCents)) / 100.0));
            m.put("priceType", priceType);
            m.put("soldAt", soldAt);
            m.put("sourceProvider", sourceProvider);
            m.put("fetchedAt", fetchedAt);
            m.put("expiresAt", expiresAt);
            m.put("url", url);
            return m;
        }

        Map<String, Object> toStorageMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("platform", platform);
            m.put("external_id", externalId);
            m.put("title", title);
            m.put("normalized_query", normalizedQuery);
            m.put("brand", brand);
            m.put("category", category);
            m.put("size_label", sizeLabel);
            m.put("condition_label", conditionLabel);
            m.put("era_tag", eraTag);
            m.put("rn_code", rnCode);
            m.put("stitch_type", stitchType);
            m.put("sold_price_cents", soldPriceCents);
            m.put("shipping_cents", shippingCents);
            m.put("price_type", priceType);
            m.put("sold_at", soldAt);
            m.put("source_provider", sourceProvider);
            m.put("fetched_at", fetchedAt);
            m.put("expires_at", expiresAt);
            m.put("url", url);
            return m;
        }

        static SoldCompRecord fromStorageMap(Map<String, Object> m) {
            return new SoldCompRecord(
                    Math.round(asDouble(m.get("id"), 0.0)),
                    asString(m.get("platform"), "ebay"),
                    asString(m.get("external_id"), ""),
                    asString(m.get("title"), ""),
                    asString(m.get("normalized_query"), ""),
                    trimToNull(asString(m.get("brand"), null)),
                    trimToNull(asString(m.get("category"), null)),
                    trimToNull(asString(m.get("size_label"), null)),
                    trimToNull(asString(m.get("condition_label"), null)),
                    trimToNull(asString(m.get("era_tag"), null)),
                    trimToNull(asString(m.get("rn_code"), null)),
                    trimToNull(asString(m.get("stitch_type"), null)),
                    Math.round(asDouble(m.get("sold_price_cents"), 0.0)),
                    Math.round(asDouble(m.get("shipping_cents"), 0.0)),
                    asString(m.get("price_type"), "sold"),
                    asString(m.get("sold_at"), ""),
                    asString(m.get("source_provider"), "soldcomps"),
                    Math.round(asDouble(m.get("fetched_at"), 0.0)),
                    Math.round(asDouble(m.get("expires_at"), 0.0)),
                    asString(m.get("url"), "")
            );
        }
    }

    static class SaleRecord {
        long id;
        Long compId;
        String platform;
        String title;
        String brand;
        String eraTag;
        long buyCostCents;
        long grossSaleCents;
        long platformFeesCents;
        long shippingCostCents;
        long netProfitCents;
        Integer daysToSell;
        String soldAt;

        SaleRecord(
                long id, Long compId, String platform, String title, String brand, String eraTag,
                long buyCostCents, long grossSaleCents, long platformFeesCents, long shippingCostCents,
                long netProfitCents, Integer daysToSell, String soldAt
        ) {
            this.id = id;
            this.compId = compId;
            this.platform = normalizePlatform(platform);
            this.title = title;
            this.brand = brand;
            this.eraTag = eraTag;
            this.buyCostCents = buyCostCents;
            this.grossSaleCents = grossSaleCents;
            this.platformFeesCents = platformFeesCents;
            this.shippingCostCents = shippingCostCents;
            this.netProfitCents = netProfitCents;
            this.daysToSell = daysToSell;
            this.soldAt = soldAt;
        }

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("compId", compId);
            m.put("platform", platform);
            m.put("title", title);
            m.put("brand", brand);
            m.put("eraTag", eraTag);
            m.put("buyCostCents", buyCostCents);
            m.put("grossSaleCents", grossSaleCents);
            m.put("platformFeesCents", platformFeesCents);
            m.put("shippingCostCents", shippingCostCents);
            m.put("netProfitCents", netProfitCents);
            m.put("buyCost", round2(buyCostCents / 100.0));
            m.put("grossSale", round2(grossSaleCents / 100.0));
            m.put("platformFees", round2(platformFeesCents / 100.0));
            m.put("shippingCost", round2(shippingCostCents / 100.0));
            m.put("netProfit", round2(netProfitCents / 100.0));
            m.put("daysToSell", daysToSell);
            m.put("soldAt", soldAt);
            return m;
        }

        Map<String, Object> toStorageMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("comp_id", compId);
            m.put("platform", platform);
            m.put("title", title);
            m.put("brand", brand);
            m.put("era_tag", eraTag);
            m.put("buy_cost_cents", buyCostCents);
            m.put("gross_sale_cents", grossSaleCents);
            m.put("platform_fees_cents", platformFeesCents);
            m.put("shipping_cost_cents", shippingCostCents);
            m.put("net_profit_cents", netProfitCents);
            m.put("days_to_sell", daysToSell);
            m.put("sold_at", soldAt);
            return m;
        }

        static SaleRecord fromStorageMap(Map<String, Object> m) {
            Long compId = m.get("comp_id") != null ? Math.round(asDouble(m.get("comp_id"), 0.0)) : null;
            if (compId != null && compId <= 0) compId = null;
            Integer days = m.get("days_to_sell") != null ? (int) Math.round(asDouble(m.get("days_to_sell"), 0.0)) : null;
            return new SaleRecord(
                    Math.round(asDouble(m.get("id"), 0.0)),
                    compId,
                    asString(m.get("platform"), "ebay"),
                    asString(m.get("title"), ""),
                    trimToNull(asString(m.get("brand"), null)),
                    trimToNull(asString(m.get("era_tag"), null)),
                    Math.round(asDouble(m.get("buy_cost_cents"), 0.0)),
                    Math.round(asDouble(m.get("gross_sale_cents"), 0.0)),
                    Math.round(asDouble(m.get("platform_fees_cents"), 0.0)),
                    Math.round(asDouble(m.get("shipping_cost_cents"), 0.0)),
                    Math.round(asDouble(m.get("net_profit_cents"), 0.0)),
                    days,
                    asString(m.get("sold_at"), "")
            );
        }
    }

    static class PricingStats {
        double medianSoldPrice;
        double p25Price;
        double p75Price;
        double averageSoldPrice;
        int rawCount;
        int sampleSize;
        int outliersRemoved;
        double mySalesMedian;
        int mySalesCount;
        Map<String, Object> platformBreakdown = new LinkedHashMap<>();
    }

    static class DbStats {
        String dbMode;
        String dbPath;
        long totalComps;
        long freshComps;
        long totalSales;
        long totalNetProfitCents;
        Map<String, Long> platforms = new LinkedHashMap<>();
        List<Map<String, Object>> topBrands = new ArrayList<>();

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dbMode", dbMode);
            m.put("dbPath", dbPath);
            m.put("totalComps", totalComps);
            m.put("freshComps", freshComps);
            m.put("totalSales", totalSales);
            m.put("totalNetProfit", round2(totalNetProfitCents / 100.0));
            m.put("platforms", platforms);
            m.put("topBrands", topBrands);
            return m;
        }
    }

    interface CompsDao {
        String mode();
        String location();
        int upsertComps(List<SoldCompRecord> comps);
        List<SoldCompRecord> findFreshComps(String normalizedQuery, String brand, String category, String eraTag, String rnCode, long nowMs);
        SaleRecord insertSale(SaleRecord sale);
        List<SaleRecord> listSales(String normalizedQuery, String brand, int limit);
        DbStats getStats(long nowMs);
    }

    /**
     * SQLite-backed CompsDao (activated automatically when sqlite-jdbc is on the runtime classpath).
     */
    static class SqliteCompsDao implements CompsDao {
        private final Path dbPath;
        private final String jdbcUrl;

        SqliteCompsDao(Path dbPath) throws SQLException {
            this.dbPath = dbPath;
            this.jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath().toString();
            initSchema();
        }

        private Connection open() throws SQLException {
            return DriverManager.getConnection(jdbcUrl);
        }

        private void initSchema() throws SQLException {
            try (Connection conn = open(); Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL;");
                st.execute("PRAGMA foreign_keys=ON;");
                st.execute("CREATE TABLE IF NOT EXISTS platforms ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "slug TEXT NOT NULL UNIQUE,"
                        + "display_name TEXT NOT NULL"
                        + ")");
                st.execute("CREATE TABLE IF NOT EXISTS sold_comps ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "platform TEXT NOT NULL REFERENCES platforms(slug),"
                        + "external_id TEXT NOT NULL,"
                        + "title TEXT NOT NULL,"
                        + "normalized_query TEXT NOT NULL,"
                        + "brand TEXT,"
                        + "category TEXT,"
                        + "size_label TEXT,"
                        + "condition_label TEXT,"
                        + "era_tag TEXT,"
                        + "rn_code TEXT,"
                        + "stitch_type TEXT,"
                        + "sold_price_cents INTEGER NOT NULL,"
                        + "shipping_cents INTEGER NOT NULL DEFAULT 0,"
                        + "price_type TEXT NOT NULL DEFAULT 'sold',"
                        + "sold_at TEXT,"
                        + "source_provider TEXT NOT NULL DEFAULT 'soldcomps',"
                        + "fetched_at INTEGER NOT NULL,"
                        + "expires_at INTEGER NOT NULL,"
                        + "url TEXT,"
                        + "UNIQUE(platform, external_id)"
                        + ")");
                st.execute("CREATE INDEX IF NOT EXISTS idx_sold_comps_lookup "
                        + "ON sold_comps (brand, category, era_tag, normalized_query)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_sold_comps_expires "
                        + "ON sold_comps (expires_at)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_sold_comps_rn "
                        + "ON sold_comps (rn_code)");
                st.execute("CREATE TABLE IF NOT EXISTS my_sales ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "comp_id INTEGER,"
                        + "platform TEXT NOT NULL REFERENCES platforms(slug),"
                        + "title TEXT NOT NULL,"
                        + "brand TEXT,"
                        + "era_tag TEXT,"
                        + "buy_cost_cents INTEGER NOT NULL DEFAULT 0,"
                        + "gross_sale_cents INTEGER NOT NULL,"
                        + "platform_fees_cents INTEGER NOT NULL DEFAULT 0,"
                        + "shipping_cost_cents INTEGER NOT NULL DEFAULT 0,"
                        + "net_profit_cents INTEGER NOT NULL,"
                        + "days_to_sell INTEGER,"
                        + "sold_at TEXT"
                        + ")");
                st.execute("CREATE INDEX IF NOT EXISTS idx_my_sales_lookup "
                        + "ON my_sales (brand, era_tag, sold_at)");
            }
            seedPlatforms();
        }

        private void seedPlatforms() throws SQLException {
            String[][] seeds = {
                    {"ebay", "eBay"}, {"poshmark", "Poshmark"}, {"depop", "Depop"},
                    {"mercari", "Mercari"}, {"grailed", "Grailed"}
            };
            try (Connection conn = open();
                 PreparedStatement ps = conn.prepareStatement(
                         "INSERT OR IGNORE INTO platforms (slug, display_name) VALUES (?, ?)")) {
                for (String[] row : seeds) {
                    ps.setString(1, row[0]);
                    ps.setString(2, row[1]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        @Override
        public String mode() { return "sqlite"; }

        @Override
        public String location() { return dbPath.toString(); }

        @Override
        public synchronized int upsertComps(List<SoldCompRecord> comps) {
            if (comps == null || comps.isEmpty()) return 0;
            int changed = 0;
            String sql = "INSERT INTO sold_comps ("
                    + "platform, external_id, title, normalized_query, brand, category, size_label, "
                    + "condition_label, era_tag, rn_code, stitch_type, sold_price_cents, shipping_cents, "
                    + "price_type, sold_at, source_provider, fetched_at, expires_at, url"
                    + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                    + "ON CONFLICT(platform, external_id) DO UPDATE SET "
                    + "title=excluded.title, normalized_query=excluded.normalized_query, "
                    + "brand=COALESCE(excluded.brand, sold_comps.brand), "
                    + "category=COALESCE(excluded.category, sold_comps.category), "
                    + "condition_label=COALESCE(excluded.condition_label, sold_comps.condition_label), "
                    + "era_tag=COALESCE(excluded.era_tag, sold_comps.era_tag), "
                    + "rn_code=COALESCE(excluded.rn_code, sold_comps.rn_code), "
                    + "sold_price_cents=excluded.sold_price_cents, "
                    + "shipping_cents=excluded.shipping_cents, "
                    + "price_type=excluded.price_type, sold_at=excluded.sold_at, "
                    + "fetched_at=excluded.fetched_at, expires_at=excluded.expires_at, url=excluded.url";

            try (Connection conn = open()) {
                conn.setAutoCommit(false);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (SoldCompRecord c : comps) {
                        ps.setString(1, c.platform);
                        ps.setString(2, c.externalId);
                        ps.setString(3, c.title);
                        ps.setString(4, c.normalizedQuery);
                        ps.setString(5, c.brand);
                        ps.setString(6, c.category);
                        ps.setString(7, c.sizeLabel);
                        ps.setString(8, c.conditionLabel);
                        ps.setString(9, c.eraTag);
                        ps.setString(10, c.rnCode);
                        ps.setString(11, c.stitchType);
                        ps.setLong(12, c.soldPriceCents);
                        ps.setLong(13, c.shippingCents);
                        ps.setString(14, c.priceType);
                        ps.setString(15, c.soldAt);
                        ps.setString(16, c.sourceProvider);
                        ps.setLong(17, c.fetchedAt);
                        ps.setLong(18, c.expiresAt);
                        ps.setString(19, c.url);
                        ps.addBatch();
                        changed++;
                    }
                    ps.executeBatch();
                    conn.commit();
                } catch (SQLException ex) {
                    conn.rollback();
                    throw ex;
                }
            } catch (SQLException ex) {
                System.err.println("SQLite upsertComps error: " + ex.getMessage());
                return 0;
            }
            return changed;
        }

        @Override
        public synchronized List<SoldCompRecord> findFreshComps(
                String normalizedQuery, String brand, String category, String eraTag, String rnCode, long nowMs
        ) {
            List<String> tokens = tokenize(normalizedQuery);
            List<SoldCompRecord> results = new ArrayList<>();
            StringBuilder sql = new StringBuilder("SELECT * FROM sold_comps WHERE expires_at > ? AND sold_price_cents > 0");
            List<Object> params = new ArrayList<>();
            params.add(nowMs);

            List<String> orClauses = new ArrayList<>();
            if (isNonBlank(normalizedQuery)) {
                orClauses.add("LOWER(normalized_query) = ?");
                params.add(normalizedQuery.toLowerCase(Locale.ROOT));
            }
            if (isNonBlank(rnCode)) {
                orClauses.add("LOWER(rn_code) = ?");
                params.add(rnCode.toLowerCase(Locale.ROOT));
            }
            if (isNonBlank(brand) && isNonBlank(eraTag)) {
                orClauses.add("(LOWER(brand) = ? AND LOWER(era_tag) = ?)");
                params.add(brand.toLowerCase(Locale.ROOT));
                params.add(eraTag.toLowerCase(Locale.ROOT));
            }
            if (!tokens.isEmpty()) {
                orClauses.add("LOWER(title) LIKE ?");
                params.add("%" + tokens.get(0).toLowerCase(Locale.ROOT) + "%");
            }
            if (!orClauses.isEmpty()) {
                sql.append(" AND (").append(String.join(" OR ", orClauses)).append(")");
            }
            sql.append(" ORDER BY sold_at DESC, fetched_at DESC LIMIT 250");

            try (Connection conn = open(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    Object p = params.get(i);
                    if (p instanceof Long l) ps.setLong(i + 1, l);
                    else ps.setString(i + 1, String.valueOf(p));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        SoldCompRecord r = mapCompRow(rs);
                        if (compMatchesFilter(r, normalizedQuery, tokens, brand, category, eraTag, rnCode)) {
                            results.add(r);
                        }
                    }
                }
            } catch (SQLException ex) {
                System.err.println("SQLite findFreshComps error: " + ex.getMessage());
            }
            return results;
        }

        private SoldCompRecord mapCompRow(ResultSet rs) throws SQLException {
            return new SoldCompRecord(
                    rs.getLong("id"),
                    rs.getString("platform"),
                    rs.getString("external_id"),
                    rs.getString("title"),
                    rs.getString("normalized_query"),
                    rs.getString("brand"),
                    rs.getString("category"),
                    rs.getString("size_label"),
                    rs.getString("condition_label"),
                    rs.getString("era_tag"),
                    rs.getString("rn_code"),
                    rs.getString("stitch_type"),
                    rs.getLong("sold_price_cents"),
                    rs.getLong("shipping_cents"),
                    rs.getString("price_type"),
                    rs.getString("sold_at"),
                    rs.getString("source_provider"),
                    rs.getLong("fetched_at"),
                    rs.getLong("expires_at"),
                    rs.getString("url")
            );
        }

        @Override
        public synchronized SaleRecord insertSale(SaleRecord s) {
            String sql = "INSERT INTO my_sales ("
                    + "comp_id, platform, title, brand, era_tag, buy_cost_cents, gross_sale_cents, "
                    + "platform_fees_cents, shipping_cost_cents, net_profit_cents, days_to_sell, sold_at"
                    + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
            try (Connection conn = open();
                 PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                if (s.compId != null) ps.setLong(1, s.compId);
                else ps.setNull(1, java.sql.Types.INTEGER);
                ps.setString(2, s.platform);
                ps.setString(3, s.title);
                ps.setString(4, s.brand);
                ps.setString(5, s.eraTag);
                ps.setLong(6, s.buyCostCents);
                ps.setLong(7, s.grossSaleCents);
                ps.setLong(8, s.platformFeesCents);
                ps.setLong(9, s.shippingCostCents);
                ps.setLong(10, s.netProfitCents);
                if (s.daysToSell != null) ps.setInt(11, s.daysToSell);
                else ps.setNull(11, java.sql.Types.INTEGER);
                ps.setString(12, s.soldAt);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) s.id = keys.getLong(1);
                }
            } catch (SQLException ex) {
                throw new RuntimeException("SQLite insertSale error: " + ex.getMessage(), ex);
            }
            return s;
        }

        @Override
        public synchronized List<SaleRecord> listSales(String normalizedQuery, String brand, int limit) {
            List<SaleRecord> out = new ArrayList<>();
            List<String> tokens = tokenize(normalizedQuery);
            String sql = "SELECT * FROM my_sales ORDER BY sold_at DESC, id DESC LIMIT 500";
            try (Connection conn = open();
                 PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long compIdVal = rs.getLong("comp_id");
                    Long compId = rs.wasNull() ? null : compIdVal;
                    int daysVal = rs.getInt("days_to_sell");
                    Integer days = rs.wasNull() ? null : daysVal;
                    SaleRecord s = new SaleRecord(
                            rs.getLong("id"), compId, rs.getString("platform"), rs.getString("title"),
                            rs.getString("brand"), rs.getString("era_tag"), rs.getLong("buy_cost_cents"),
                            rs.getLong("gross_sale_cents"), rs.getLong("platform_fees_cents"),
                            rs.getLong("shipping_cost_cents"), rs.getLong("net_profit_cents"),
                            days, rs.getString("sold_at")
                    );
                    if (saleMatchesFilter(s, normalizedQuery, tokens, brand)) {
                        out.add(s);
                        if (out.size() >= limit) break;
                    }
                }
            } catch (SQLException ex) {
                System.err.println("SQLite listSales error: " + ex.getMessage());
            }
            return out;
        }

        @Override
        public synchronized DbStats getStats(long nowMs) {
            DbStats stats = new DbStats();
            stats.dbMode = mode();
            stats.dbPath = location();
            try (Connection conn = open(); Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sold_comps")) {
                    if (rs.next()) stats.totalComps = rs.getLong(1);
                }
                try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM sold_comps WHERE expires_at > ?")) {
                    ps.setLong(1, nowMs);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) stats.freshComps = rs.getLong(1);
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(net_profit_cents), 0) FROM my_sales")) {
                    if (rs.next()) {
                        stats.totalSales = rs.getLong(1);
                        stats.totalNetProfitCents = rs.getLong(2);
                    }
                }
                try (ResultSet rs = st.executeQuery("SELECT platform, COUNT(*) FROM sold_comps GROUP BY platform")) {
                    while (rs.next()) {
                        stats.platforms.put(rs.getString(1), rs.getLong(2));
                    }
                }
                try (ResultSet rs = st.executeQuery(
                        "SELECT brand, COUNT(*) AS cnt FROM sold_comps "
                                + "WHERE brand IS NOT NULL AND brand != '' "
                                + "GROUP BY brand ORDER BY cnt DESC LIMIT 8")) {
                    while (rs.next()) {
                        Map<String, Object> b = new LinkedHashMap<>();
                        b.put("brand", rs.getString(1));
                        b.put("count", rs.getLong(2));
                        stats.topBrands.add(b);
                    }
                }
            } catch (SQLException ex) {
                System.err.println("SQLite getStats error: " + ex.getMessage());
            }
            return stats;
        }
    }

    /**
     * Zero-dependency JSON-Lines local store fallback implementing the exact same CompsDao
     * schema (platforms, sold_comps with UNIQUE(platform, external_id), my_sales) and
     * in-memory lookup indexes on (brand, category, era_tag, normalized_query, rn_code).
     */
    static class JsonlCompsDao implements CompsDao {
        private final Path dir;
        private final Path platformsFile;
        private final Path compsFile;
        private final Path salesFile;

        private final Map<String, SoldCompRecord> compsByKey = new LinkedHashMap<>();
        private final Map<String, Set<String>> queryIndex = new HashMap<>();
        private final Map<String, Set<String>> brandEraIndex = new HashMap<>();
        private final Map<String, Set<String>> rnIndex = new HashMap<>();
        private final List<SaleRecord> sales = new ArrayList<>();

        private final AtomicLong nextCompId = new AtomicLong(1L);
        private final AtomicLong nextSaleId = new AtomicLong(1L);

        JsonlCompsDao(Path dataDir) throws IOException {
            this.dir = dataDir;
            this.platformsFile = dataDir.resolve("platforms.jsonl");
            this.compsFile = dataDir.resolve("sold_comps.jsonl");
            this.salesFile = dataDir.resolve("my_sales.jsonl");
            Files.createDirectories(dataDir);
            ensurePlatformsSeeded();
            loadAll();
        }

        private void ensurePlatformsSeeded() throws IOException {
            if (Files.exists(platformsFile)) return;
            List<String> rows = List.of(
                    "{\"slug\":\"ebay\",\"display_name\":\"eBay\"}",
                    "{\"slug\":\"poshmark\",\"display_name\":\"Poshmark\"}",
                    "{\"slug\":\"depop\",\"display_name\":\"Depop\"}",
                    "{\"slug\":\"mercari\",\"display_name\":\"Mercari\"}",
                    "{\"slug\":\"grailed\",\"display_name\":\"Grailed\"}"
            );
            Files.write(platformsFile, rows, StandardCharsets.UTF_8);
        }

        private synchronized void loadAll() throws IOException {
            compsByKey.clear();
            queryIndex.clear();
            brandEraIndex.clear();
            rnIndex.clear();
            sales.clear();

            if (Files.exists(compsFile)) {
                try (BufferedReader br = Files.newBufferedReader(compsFile, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty()) continue;
                        try {
                            Map<String, Object> m = parseJsonObject(line);
                            SoldCompRecord c = SoldCompRecord.fromStorageMap(m);
                            if (c.id <= 0) c.id = nextCompId.getAndIncrement();
                            else if (c.id >= nextCompId.get()) nextCompId.set(c.id + 1);
                            compsByKey.put(c.uniqueKey(), c);
                            indexComp(c);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            if (Files.exists(salesFile)) {
                try (BufferedReader br = Files.newBufferedReader(salesFile, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty()) continue;
                        try {
                            Map<String, Object> m = parseJsonObject(line);
                            SaleRecord s = SaleRecord.fromStorageMap(m);
                            if (s.id <= 0) s.id = nextSaleId.getAndIncrement();
                            else if (s.id >= nextSaleId.get()) nextSaleId.set(s.id + 1);
                            sales.add(s);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }

        private void indexComp(SoldCompRecord c) {
            String key = c.uniqueKey();
            if (isNonBlank(c.normalizedQuery)) {
                queryIndex.computeIfAbsent(c.normalizedQuery.toLowerCase(Locale.ROOT), k -> new HashSet<>()).add(key);
            }
            if (isNonBlank(c.brand) || isNonBlank(c.category) || isNonBlank(c.eraTag)) {
                String composite = nullToEmpty(c.brand).toLowerCase(Locale.ROOT) + "|"
                        + nullToEmpty(c.category).toLowerCase(Locale.ROOT) + "|"
                        + nullToEmpty(c.eraTag).toLowerCase(Locale.ROOT);
                brandEraIndex.computeIfAbsent(composite, k -> new HashSet<>()).add(key);
            }
            if (isNonBlank(c.rnCode)) {
                rnIndex.computeIfAbsent(c.rnCode.toLowerCase(Locale.ROOT), k -> new HashSet<>()).add(key);
            }
        }

        private void persistComps() throws IOException {
            Path tmp = dir.resolve("sold_comps.jsonl.tmp");
            try (BufferedWriter bw = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                for (SoldCompRecord c : compsByKey.values()) {
                    bw.write(MiniJson.stringify(c.toStorageMap()));
                    bw.newLine();
                }
            }
            Files.move(tmp, compsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }

        private void persistSales() throws IOException {
            Path tmp = dir.resolve("my_sales.jsonl.tmp");
            try (BufferedWriter bw = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                for (SaleRecord s : sales) {
                    bw.write(MiniJson.stringify(s.toStorageMap()));
                    bw.newLine();
                }
            }
            Files.move(tmp, salesFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }

        @Override
        public String mode() { return "jsonl"; }

        @Override
        public String location() { return compsFile.toString(); }

        @Override
        public synchronized int upsertComps(List<SoldCompRecord> comps) {
            if (comps == null || comps.isEmpty()) return 0;
            int count = 0;
            for (SoldCompRecord incoming : comps) {
                String key = incoming.uniqueKey();
                SoldCompRecord existing = compsByKey.get(key);
                if (existing != null) {
                    incoming.id = existing.id;
                    if (incoming.brand == null) incoming.brand = existing.brand;
                    if (incoming.category == null) incoming.category = existing.category;
                    if (incoming.eraTag == null) incoming.eraTag = existing.eraTag;
                    if (incoming.rnCode == null) incoming.rnCode = existing.rnCode;
                    if (incoming.conditionLabel == null) incoming.conditionLabel = existing.conditionLabel;
                } else {
                    incoming.id = nextCompId.getAndIncrement();
                }
                compsByKey.put(key, incoming);
                indexComp(incoming);
                count++;
            }
            try {
                persistComps();
            } catch (IOException ex) {
                System.err.println("JSONL persistComps error: " + ex.getMessage());
            }
            return count;
        }

        @Override
        public synchronized List<SoldCompRecord> findFreshComps(
                String normalizedQuery, String brand, String category, String eraTag, String rnCode, long nowMs
        ) {
            Set<String> candidateKeys = new HashSet<>();
            if (isNonBlank(normalizedQuery)) {
                Set<String> qHits = queryIndex.get(normalizedQuery.toLowerCase(Locale.ROOT));
                if (qHits != null) candidateKeys.addAll(qHits);
            }
            if (isNonBlank(rnCode)) {
                Set<String> rnHits = rnIndex.get(rnCode.toLowerCase(Locale.ROOT));
                if (rnHits != null) candidateKeys.addAll(rnHits);
            }
            if (isNonBlank(brand) || isNonBlank(eraTag) || isNonBlank(category)) {
                String composite = nullToEmpty(brand).toLowerCase(Locale.ROOT) + "|"
                        + nullToEmpty(category).toLowerCase(Locale.ROOT) + "|"
                        + nullToEmpty(eraTag).toLowerCase(Locale.ROOT);
                Set<String> beHits = brandEraIndex.get(composite);
                if (beHits != null) candidateKeys.addAll(beHits);
            }

            List<String> tokens = tokenize(normalizedQuery);
            List<SoldCompRecord> out = new ArrayList<>();
            // Check indexed candidates first; if fewer than threshold, scan full in-memory map for token overlap
            Iterable<SoldCompRecord> pool = candidateKeys.size() >= MIN_FRESH_COMPS_THRESHOLD
                    ? keysToRecords(candidateKeys)
                    : compsByKey.values();

            for (SoldCompRecord c : pool) {
                if (c.expiresAt <= nowMs || c.soldPriceCents <= 0) continue;
                if (compMatchesFilter(c, normalizedQuery, tokens, brand, category, eraTag, rnCode)) {
                    out.add(c);
                }
            }
            return out;
        }

        private List<SoldCompRecord> keysToRecords(Set<String> keys) {
            List<SoldCompRecord> list = new ArrayList<>(keys.size());
            for (String k : keys) {
                SoldCompRecord r = compsByKey.get(k);
                if (r != null) list.add(r);
            }
            return list;
        }

        @Override
        public synchronized SaleRecord insertSale(SaleRecord sale) {
            sale.id = nextSaleId.getAndIncrement();
            sales.add(sale);
            try {
                persistSales();
            } catch (IOException ex) {
                throw new RuntimeException("JSONL persistSales error: " + ex.getMessage(), ex);
            }
            return sale;
        }

        @Override
        public synchronized List<SaleRecord> listSales(String normalizedQuery, String brand, int limit) {
            List<String> tokens = tokenize(normalizedQuery);
            List<SaleRecord> copy = new ArrayList<>(sales);
            copy.sort((a, b) -> {
                String sa = a.soldAt != null ? a.soldAt : "";
                String sb = b.soldAt != null ? b.soldAt : "";
                int cmp = sb.compareTo(sa);
                return cmp != 0 ? cmp : Long.compare(b.id, a.id);
            });
            List<SaleRecord> out = new ArrayList<>();
            for (SaleRecord s : copy) {
                if (saleMatchesFilter(s, normalizedQuery, tokens, brand)) {
                    out.add(s);
                    if (out.size() >= limit) break;
                }
            }
            return out;
        }

        @Override
        public synchronized DbStats getStats(long nowMs) {
            DbStats stats = new DbStats();
            stats.dbMode = mode();
            stats.dbPath = location();
            stats.totalComps = compsByKey.size();
            stats.totalSales = sales.size();

            Map<String, Long> brandCounts = new HashMap<>();
            for (SoldCompRecord c : compsByKey.values()) {
                if (c.expiresAt > nowMs) stats.freshComps++;
                stats.platforms.merge(c.platform, 1L, Long::sum);
                if (isNonBlank(c.brand)) {
                    brandCounts.merge(c.brand, 1L, Long::sum);
                }
            }
            for (SaleRecord s : sales) {
                stats.totalNetProfitCents += s.netProfitCents;
            }
            List<Map.Entry<String, Long>> sortedBrands = new ArrayList<>(brandCounts.entrySet());
            sortedBrands.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
            for (int i = 0; i < Math.min(8, sortedBrands.size()); i++) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("brand", sortedBrands.get(i).getKey());
                b.put("count", sortedBrands.get(i).getValue());
                stats.topBrands.add(b);
            }
            return stats;
        }
    }

    // -------------------------------------------------------------------------
    // Minimal Zero-Dependency JSON Parser & Serializer (MiniJson)
    // -------------------------------------------------------------------------

    static class MiniJson {
        private final String s;
        private int pos = 0;

        private MiniJson(String s) { this.s = s != null ? s : ""; }

        static Object parse(String json) {
            if (json == null || json.isBlank()) return null;
            MiniJson p = new MiniJson(json);
            p.skipWs();
            Object v = p.readValue();
            return v;
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private Object readValue() {
            skipWs();
            if (pos >= s.length()) return null;
            char ch = s.charAt(pos);
            if (ch == '{') return readObject();
            if (ch == '[') return readArray();
            if (ch == '"') return readString();
            if (ch == 't' && s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (ch == 'f' && s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (ch == 'n' && s.startsWith("null", pos)) { pos += 4; return null; }
            return readNumber();
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // '{'
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return map; }
            while (pos < s.length()) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') break;
                String key = readString();
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ':') pos++;
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < s.length() && s.charAt(pos) == '}') { pos++; break; }
                break;
            }
            return map;
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++; // '['
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (pos < s.length()) {
                list.add(readValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < s.length() && s.charAt(pos) == ']') { pos++; break; }
                break;
            }
            return list;
        }

        private String readString() {
            StringBuilder sb = new StringBuilder();
            pos++; // opening '"'
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') break;
                if (c == '\\' && pos < s.length()) {
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 <= s.length()) {
                                String hex = s.substring(pos, pos + 4);
                                try { sb.append((char) Integer.parseInt(hex, 16)); } catch (NumberFormatException ignored) {}
                                pos += 4;
                            }
                        }
                        default -> sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private Number readNumber() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++;
                else break;
            }
            String numStr = s.substring(start, pos);
            if (numStr.isEmpty()) return 0;
            try {
                if (numStr.indexOf('.') >= 0 || numStr.indexOf('e') >= 0 || numStr.indexOf('E') >= 0) {
                    return Double.parseDouble(numStr);
                }
                return Long.parseLong(numStr);
            } catch (NumberFormatException ex) {
                return 0;
            }
        }

        static String stringify(Object obj) {
            StringBuilder sb = new StringBuilder();
            write(obj, sb);
            return sb.toString();
        }

        private static void write(Object obj, StringBuilder sb) {
            if (obj == null) {
                sb.append("null");
            } else if (obj instanceof String str) {
                sb.append('"').append(escapeJson(str)).append('"');
            } else if (obj instanceof Boolean || obj instanceof Integer || obj instanceof Long) {
                sb.append(obj);
            } else if (obj instanceof Double d) {
                if (d.isNaN() || d.isInfinite()) sb.append("0");
                else if (Math.rint(d) == d && Math.abs(d) < 1e15) sb.append(String.format(Locale.US, "%.2f", d));
                else sb.append(d);
            } else if (obj instanceof Number n) {
                sb.append(n);
            } else if (obj instanceof Map<?, ?> map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append('"').append(escapeJson(String.valueOf(e.getKey()))).append("\":");
                    write(e.getValue(), sb);
                }
                sb.append('}');
            } else if (obj instanceof Iterable<?> it) {
                sb.append('[');
                boolean first = true;
                for (Object item : it) {
                    if (!first) sb.append(',');
                    first = false;
                    write(item, sb);
                }
                sb.append(']');
            } else {
                sb.append('"').append(escapeJson(String.valueOf(obj))).append('"');
            }
        }
    }

    // -------------------------------------------------------------------------
    // Utility Methods
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObject(String json) {
        Object parsed = MiniJson.parse(json);
        if (parsed instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return new LinkedHashMap<>();
    }

    private static long parsePriceToCents(Object raw) {
        if (raw == null) return 0L;
        if (raw instanceof Number n) return Math.round(n.doubleValue() * 100.0);
        String str = String.valueOf(raw).replaceAll("[^0-9.-]", "").trim();
        if (str.isEmpty()) return 0L;
        try {
            return Math.round(Double.parseDouble(str) * 100.0);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static long readMoneyCents(Map<String, Object> req, String centsKey, String... dollarKeys) {
        if (req.containsKey(centsKey) && req.get(centsKey) != null) {
            return Math.round(asDouble(req.get(centsKey), 0.0));
        }
        for (String dk : dollarKeys) {
            if (req.containsKey(dk) && req.get(dk) != null) {
                return parsePriceToCents(req.get(dk));
            }
        }
        return 0L;
    }

    private static double asDouble(Object val, double fallback) {
        if (val == null) return fallback;
        if (val instanceof Number n) return n.doubleValue();
        try {
            String s = String.valueOf(val).replaceAll("[^0-9.-]", "").trim();
            return s.isEmpty() ? fallback : Double.parseDouble(s);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String asString(Object val, String fallback) {
        return val == null ? fallback : String.valueOf(val);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return null;
    }

    private static String trimToNull(String s) {
        return isNonBlank(s) ? s.trim() : null;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String extractQueryParam(String rawQuery, String key) {
        if (!isNonBlank(rawQuery)) return null;
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && parts[0].equals(key)) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String readBody(InputStream is) throws IOException {
        return readStream(is);
    }

    private static String readStream(InputStream is) throws IOException {
        if (is == null) return "";
        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void sendCorsPreflight(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        exchange.sendResponseHeaders(204, -1);
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        sendText(exchange, status, "application/json; charset=utf-8", json);
    }

    private static void sendText(HttpExchange exchange, int status, String contentType, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}
