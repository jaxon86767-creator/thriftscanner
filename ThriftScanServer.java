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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    private static final int SCOUR_SOLD_THRESHOLD = 10;
    private static final String SOLDCOMPS_BASE_URL = "https://api.sold-comps.com";
    private static final Set<String> SUPPORTED_PLATFORMS = Set.of("ebay", "poshmark", "depop", "mercari", "grailed");

    // Preserve garment/product nouns! Only strip noisy listing filler words.
    private static final Set<String> NOISE_WORDS = Set.of(
            "used", "new", "pre-owned", "preowned", "nwt", "nwot", "euc", "guc", "bnwt",
            "mens", "men", "womens", "women", "unisex", "adult", "kids", "youth",
            "item", "garment", "clothing", "apparel", "authentic", "genuine", "rare",
            "hard", "find", "htf", "with", "and", "the", "for", "from", "size", "sz", "lot", "of", "in"
    );

    private static final Set<String> GARMENT_NOUNS = Set.of(
            "tee", "t-shirt", "tshirt", "shirt", "hoodie", "sweatshirt", "crewneck", "pullover",
            "jacket", "coat", "vest", "parka", "windbreaker", "blazer", "flannel", "polo",
            "sweater", "cardigan", "jersey", "jeans", "pants", "trousers", "shorts", "joggers",
            "sweatpants", "skirt", "dress", "jumpsuit", "overalls", "romper", "shoes", "sneakers",
            "boots", "loafers", "sandals", "heels", "hat", "cap", "beanie", "snapback", "bag",
            "purse", "tote", "backpack", "wallet", "belt", "scarf", "sunglasses", "watch", "ring"
    );

    private static final Pattern RN_PATTERN = Pattern.compile("\\bRN\\s*#?\\s*(\\d{4,7})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_CODE_PATTERN = Pattern.compile("\\b([A-Z]{1,4}\\d{3,6}(?:[-\\s]?[A-Z0-9]{2,4})?)\\b");
    private static final Pattern SIZE_PATTERN = Pattern.compile("\\b(XXS|XS|XXL|XXXL|2XL|3XL|4XL|XL|S|M|L|Small|Medium|Large)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ERA_PATTERN = Pattern.compile("\\b(70s|80s|90s|Y2K|2000s|00s|199\\d|198\\d|201\\d|Modern)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern STITCH_PATTERN = Pattern.compile("\\b(single\\s*stitch|double\\s*stitch|chain\\s*stitch)\\b", Pattern.CASE_INSENSITIVE);

    private static final ExecutorService API_POOL = Executors.newFixedThreadPool(6);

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

        server.setExecutor(Executors.newFixedThreadPool(10));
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

    /**
     * eBay Browse API active listing search with automatic query cascade fallback
     * so overly specific queries don't silently return 0 items.
     */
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
        String brand = trimToNull(extractQueryParam(rawQuery, "brand"));
        String category = trimToNull(extractQueryParam(rawQuery, "category"));
        List<String> cascade = buildQueryCascade(q.trim(), brand, category);

        if (!isEbayConfigured()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "EBAY_CLIENT_ID / EBAY_CLIENT_SECRET not configured");
            err.put("ebayConfigured", false);
            err.put("queriesTried", cascade);
            err.put("itemSummaries", Collections.emptyList());
            sendJson(exchange, 503, MiniJson.stringify(err));
            return;
        }

        try {
            List<String> tried = new ArrayList<>();
            Map<String, Object> bestResp = null;
            String queryUsed = q.trim();
            for (String candidate : cascade) {
                tried.add(candidate);
                String rawJson = searchEbayBrowse(candidate, 25);
                Map<String, Object> parsed = parseJsonObject(rawJson);
                Object items = parsed.get("itemSummaries");
                int count = items instanceof List<?> l ? l.size() : 0;
                if (bestResp == null || count > 0) {
                    bestResp = parsed;
                    queryUsed = candidate;
                }
                if (count >= 3) break;
            }
            if (bestResp == null) bestResp = new LinkedHashMap<>();
            bestResp.put("queryUsed", queryUsed);
            bestResp.put("queriesTried", tried);
            sendJson(exchange, 200, MiniJson.stringify(bestResp));
        } catch (Exception ex) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", ex.getMessage());
            err.put("ebayConfigured", true);
            err.put("queriesTried", cascade);
            sendJson(exchange, 502, MiniJson.stringify(err));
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
     * Multi-database read-through cache & cascading valuation endpoint for
     * both /api/ebay/sold and /api/comps/all.
     *
     * Scours in order:
     *   0. Local DB cache (fresh 7-day TTL) + personal sales ledger (my_sales)
     *   1. eBay Sold via SoldComps /v1/scrape (exactMatch=true -> exactMatch=false -> broader query cascade)
     *   2. Poshmark Sold (/v1/poshmark/sold) & Mercari Sold (/v1/mercari) in parallel when scouring or thin
     *   3. eBay Active via official Browse API (free) OR SoldComps sold=false fallback
     *
     * Computes condition-adjusted, relevance-weighted, IQR-trimmed estimatedResalePrice + confidenceScore.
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
        if (!isNonBlank(q)) q = extractQueryParam(rawQuery, "keyword");
        if (!isNonBlank(q)) {
            sendJson(exchange, 400, "{\"error\":\"Missing q parameter\"}");
            return;
        }
        q = q.trim();
        String brand = trimToNull(extractQueryParam(rawQuery, "brand"));
        if (brand == null) brand = inferBrand(q);
        String category = trimToNull(extractQueryParam(rawQuery, "category"));
        if (category == null) category = inferCategory(q);
        String eraTag = trimToNull(extractQueryParam(rawQuery, "era"));
        if (eraTag == null) eraTag = extractEraTag(q);
        String rnCode = trimToNull(extractQueryParam(rawQuery, "rn"));
        if (rnCode == null) rnCode = extractRnCode(q);
        String targetConditionRaw = trimToNull(extractQueryParam(rawQuery, "condition"));
        String targetCondition = normalizeConditionBucket(targetConditionRaw != null ? targetConditionRaw : "good");
        String sizeFilter = trimToNull(extractQueryParam(rawQuery, "size"));

        boolean forceRefresh = isTruthy(extractQueryParam(rawQuery, "refresh"));
        boolean scourAll = isTruthy(extractQueryParam(rawQuery, "scour"));
        if (scourAll) forceRefresh = true;

        String normalizedQuery = normalizeQuery(q);
        List<String> cascade = buildQueryCascade(q, brand, category);
        List<String> queriesTried = new ArrayList<>();
        List<Map<String, Object>> sourcesChecked = new ArrayList<>();

        long now = System.currentTimeMillis();
        String soldCompsKey = trimToNull(System.getenv("SOLDCOMPS_API_KEY"));
        boolean soldCompsConfigured = soldCompsKey != null;
        boolean ebayConfigured = isEbayConfigured();

        // Step 0: Check local DB (fresh comps)
        Map<String, SoldCompRecord> merged = new LinkedHashMap<>();
        List<SoldCompRecord> localFresh = compsDb.findFreshComps(normalizedQuery, brand, category, eraTag, rnCode, now, false);
        int localSoldFresh = 0;
        int localActiveFresh = 0;
        for (SoldCompRecord c : localFresh) {
            double rel = scoreComp(c, normalizedQuery, brand, category, eraTag, rnCode);
            if (rel >= 0.25) {
                merged.put(c.uniqueKey(), c);
                if ("active".equalsIgnoreCase(c.priceType)) localActiveFresh++;
                else localSoldFresh++;
            }
        }
        sourcesChecked.add(sourceStatus("Local DB Cache", merged.isEmpty() ? "miss" : "hit",
                merged.size(), localSoldFresh + " sold, " + localActiveFresh + " active"));

        boolean usedLiveApi = false;
        int newlySavedCount = 0;
        List<String> warnings = new ArrayList<>();

        // Step 1: eBay Sold via SoldComps with cascading query & exactMatch fallback
        boolean needSoldLive = forceRefresh || localSoldFresh < MIN_FRESH_COMPS_THRESHOLD;
        if (needSoldLive) {
            if (soldCompsConfigured) {
                List<SoldCompRecord> ebaySoldLive = new ArrayList<>();
                String ebaySoldDetail = null;
                boolean ebaySoldErrored = false;

                for (int i = 0; i < cascade.size(); i++) {
                    String candidate = cascade.get(i);
                    boolean tryExact = (i == 0);
                    String attemptLabel = candidate + (tryExact ? " [exact]" : " [broad]");
                    queriesTried.add(attemptLabel);
                    try {
                        List<SoldCompRecord> batch = fetchSoldCompsEbay(
                                candidate, normalizedQuery, brand, category, eraTag, rnCode,
                                soldCompsKey, now, true, tryExact
                        );
                        usedLiveApi = true;
                        ebaySoldLive.addAll(batch);
                        if (tryExact && batch.size() < MIN_FRESH_COMPS_THRESHOLD) {
                            // Retry SAME primary query with exactMatch=false before broadening words!
                            String looseLabel = candidate + " [loose]";
                            queriesTried.add(looseLabel);
                            List<SoldCompRecord> looseBatch = fetchSoldCompsEbay(
                                    candidate, normalizedQuery, brand, category, eraTag, rnCode,
                                    soldCompsKey, now, true, false
                            );
                            ebaySoldLive.addAll(looseBatch);
                        }
                        if (countUnique(ebaySoldLive) >= MIN_FRESH_COMPS_THRESHOLD) {
                            ebaySoldDetail = "matched via '" + candidate + "'";
                            break;
                        }
                    } catch (Exception ex) {
                        ebaySoldErrored = true;
                        ebaySoldDetail = ex.getMessage();
                        warnings.add("eBay Sold (SoldComps): " + ex.getMessage());
                        // Don't burn more retries on 401/429 quota_exceeded
                        if (ex.getMessage() != null && (ex.getMessage().contains("HTTP 401")
                                || ex.getMessage().contains("quota_exceeded"))) {
                            break;
                        }
                    }
                }

                List<SoldCompRecord> dedupedEbay = dedupeList(ebaySoldLive);
                if (!dedupedEbay.isEmpty()) {
                    newlySavedCount += compsDb.upsertComps(dedupedEbay);
                    for (SoldCompRecord c : dedupedEbay) merged.put(c.uniqueKey(), c);
                }
                sourcesChecked.add(sourceStatus("eBay Sold (SoldComps)",
                        ebaySoldErrored && dedupedEbay.isEmpty() ? "error" : (dedupedEbay.isEmpty() ? "empty" : "ok"),
                        dedupedEbay.size(), ebaySoldDetail != null ? ebaySoldDetail : "0 results"));
            } else {
                sourcesChecked.add(sourceStatus("eBay Sold (SoldComps)", "unconfigured", 0, "Set SOLDCOMPS_API_KEY"));
                warnings.add("SOLDCOMPS_API_KEY not set — checking active eBay listings & local DB only.");
            }
        }

        // Count current sold comps so far
        int currentSoldCount = countByType(merged.values(), false);

        // Step 2: Multi-platform scouring — Poshmark Sold & Mercari Sold (parallel)
        boolean needCrossPlatform = soldCompsConfigured && (scourAll || forceRefresh || currentSoldCount < SCOUR_SOLD_THRESHOLD);
        if (needCrossPlatform && !hasFatalAuthOrQuotaError(warnings)) {
            String scourQuery = cascade.size() > 1 && currentSoldCount < 3 ? cascade.get(1) : cascade.get(0);
            String finalBrand = brand;
            String finalCategory = category;
            String finalEra = eraTag;
            String finalRn = rnCode;

            CompletableFuture<PlatformFetchResult> poshFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    List<SoldCompRecord> items = fetchSoldCompsPoshmark(
                            scourQuery, normalizedQuery, finalBrand, finalCategory, finalEra, finalRn, soldCompsKey, now);
                    return new PlatformFetchResult("Poshmark Sold", items, null, "query '" + scourQuery + "'");
                } catch (Exception ex) {
                    return new PlatformFetchResult("Poshmark Sold", Collections.emptyList(), ex.getMessage(), ex.getMessage());
                }
            }, API_POOL);

            CompletableFuture<PlatformFetchResult> mercariFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    List<SoldCompRecord> items = fetchSoldCompsMercari(
                            scourQuery, normalizedQuery, finalBrand, finalCategory, finalEra, finalRn, soldCompsKey, now);
                    return new PlatformFetchResult("Mercari Sold", items, null, "query '" + scourQuery + "'");
                } catch (Exception ex) {
                    return new PlatformFetchResult("Mercari Sold", Collections.emptyList(), ex.getMessage(), ex.getMessage());
                }
            }, API_POOL);

            for (CompletableFuture<PlatformFetchResult> f : List.of(poshFuture, mercariFuture)) {
                try {
                    PlatformFetchResult res = f.get(28, TimeUnit.SECONDS);
                    usedLiveApi = true;
                    if (!res.items.isEmpty()) {
                        newlySavedCount += compsDb.upsertComps(res.items);
                        for (SoldCompRecord c : res.items) merged.put(c.uniqueKey(), c);
                    }
                    sourcesChecked.add(sourceStatus(res.name,
                            res.error != null ? "error" : (res.items.isEmpty() ? "empty" : "ok"),
                            res.items.size(), res.detail));
                } catch (Exception ex) {
                    sourcesChecked.add(sourceStatus("Marketplace", "error", 0, ex.getMessage()));
                }
            }
        }

        currentSoldCount = countByType(merged.values(), false);
        int currentActiveCount = countByType(merged.values(), true);

        // Step 3: Active eBay Listings (Official Browse API first — FREE; fallback SoldComps sold=false)
        boolean needActive = forceRefresh || scourAll || currentActiveCount < 3 || currentSoldCount < MIN_FRESH_COMPS_THRESHOLD;
        if (needActive) {
            if (ebayConfigured) {
                try {
                    List<SoldCompRecord> activeLive = new ArrayList<>();
                    String matchedActiveQ = cascade.get(0);
                    for (String candidate : cascade) {
                        List<SoldCompRecord> batch = fetchEbayBrowseComps(
                                candidate, normalizedQuery, brand, category, eraTag, rnCode, now);
                        activeLive.addAll(batch);
                        matchedActiveQ = candidate;
                        if (batch.size() >= 3) break;
                    }
                    List<SoldCompRecord> dedupedActive = dedupeList(activeLive);
                    if (!dedupedActive.isEmpty()) {
                        newlySavedCount += compsDb.upsertComps(dedupedActive);
                        for (SoldCompRecord c : dedupedActive) merged.put(c.uniqueKey(), c);
                    }
                    sourcesChecked.add(sourceStatus("eBay Active (Browse API)",
                            dedupedActive.isEmpty() ? "empty" : "ok",
                            dedupedActive.size(), "matched via '" + matchedActiveQ + "'"));
                } catch (Exception ex) {
                    warnings.add("eBay Browse API: " + ex.getMessage());
                    sourcesChecked.add(sourceStatus("eBay Active (Browse API)", "error", 0, ex.getMessage()));
                }
            } else {
                sourcesChecked.add(sourceStatus("eBay Active (Browse API)", "unconfigured", 0,
                        "Set EBAY_CLIENT_ID & EBAY_CLIENT_SECRET"));
                // If Browse API is unconfigured AND sold data is thin, try SoldComps active mode (sold=false)
                if (soldCompsConfigured && currentSoldCount < MIN_FRESH_COMPS_THRESHOLD && !hasFatalAuthOrQuotaError(warnings)) {
                    String activeQ = cascade.size() > 1 ? cascade.get(1) : cascade.get(0);
                    try {
                        List<SoldCompRecord> scActive = fetchSoldCompsEbay(
                                activeQ, normalizedQuery, brand, category, eraTag, rnCode,
                                soldCompsKey, now, false, false);
                        usedLiveApi = true;
                        if (!scActive.isEmpty()) {
                            newlySavedCount += compsDb.upsertComps(scActive);
                            for (SoldCompRecord c : scActive) merged.put(c.uniqueKey(), c);
                        }
                        sourcesChecked.add(sourceStatus("eBay Active (SoldComps)",
                                scActive.isEmpty() ? "empty" : "ok",
                                scActive.size(), "fallback query '" + activeQ + "'"));
                    } catch (Exception ex) {
                        warnings.add("eBay Active (SoldComps): " + ex.getMessage());
                        sourcesChecked.add(sourceStatus("eBay Active (SoldComps)", "error", 0, ex.getMessage()));
                    }
                }
            }
        }

        // Step 4: Emergency stale local DB fallback if everything returned 0
        if (merged.isEmpty()) {
            List<SoldCompRecord> stale = compsDb.findFreshComps(normalizedQuery, brand, category, eraTag, rnCode, now, true);
            for (SoldCompRecord c : stale) {
                if (scoreComp(c, normalizedQuery, brand, category, eraTag, rnCode) >= 0.25) {
                    merged.put(c.uniqueKey(), c);
                }
            }
            if (!merged.isEmpty()) {
                warnings.add("Showing older cached comps (live search returned 0).");
            }
        }

        // Score, sort by relevance then recency, and compute condition-adjusted multi-source valuation
        List<ScoredComp> scoredAll = new ArrayList<>();
        for (SoldCompRecord c : merged.values()) {
            double rel = scoreComp(c, normalizedQuery, brand, category, eraTag, rnCode);
            if (sizeFilter != null && isNonBlank(c.sizeLabel) && sizeFilter.equalsIgnoreCase(c.sizeLabel)) {
                rel = Math.min(1.0, rel + 0.08);
            }
            // Keep all comps returned directly from the live search OR meeting minimal relevance
            if (rel >= 0.20 || c.fetchedAt >= now - 10_000L) {
                scoredAll.add(new ScoredComp(c, Math.max(0.20, rel)));
            }
        }
        // Sort: sold first (within similar relevance), then relevance desc, then soldAt desc
        scoredAll.sort((a, b) -> {
            boolean aSold = !"active".equalsIgnoreCase(a.comp.priceType);
            boolean bSold = !"active".equalsIgnoreCase(b.comp.priceType);
            if (aSold != bSold && Math.abs(a.relevance - b.relevance) < 0.25) {
                return aSold ? -1 : 1;
            }
            int relCmp = Double.compare(Math.round(b.relevance * 10.0), Math.round(a.relevance * 10.0));
            if (relCmp != 0) return relCmp;
            String sa = a.comp.soldAt != null ? a.comp.soldAt : "";
            String sb = b.comp.soldAt != null ? b.comp.soldAt : "";
            return sb.compareTo(sa);
        });

        List<SaleRecord> matchingSales = compsDb.listSales(normalizedQuery, brand, 25);
        ValuationResult val = computeValuation(scoredAll, matchingSales, targetCondition);

        String sourceLabel;
        if (val.mySalesCount >= 3 && val.mySalesMedian > 0) {
            sourceLabel = "my_sales";
        } else if (usedLiveApi && newlySavedCount > 0) {
            sourceLabel = "live_and_saved";
        } else if (val.soldCount > 0) {
            sourceLabel = "cache";
        } else if (val.activeCount > 0) {
            sourceLabel = "active_estimate";
        } else if (usedLiveApi) {
            sourceLabel = "live_empty";
        } else {
            sourceLabel = "empty";
        }

        List<Map<String, Object>> itemsOut = new ArrayList<>();
        int limit = Math.min(40, scoredAll.size());
        for (int i = 0; i < limit; i++) {
            ScoredComp sc = scoredAll.get(i);
            Map<String, Object> m = sc.comp.toJsonMap();
            m.put("relevanceScore", Math.round(sc.relevance * 100));
            m.put("conditionBucket", normalizeConditionBucket(sc.comp.conditionLabel));
            m.put("adjustedPrice", round2(adjustPriceForCondition(
                    (sc.comp.soldPriceCents + Math.max(0L, sc.comp.shippingCents)) / 100.0,
                    sc.comp.conditionLabel,
                    targetCondition,
                    sc.comp.priceType
            )));
            itemsOut.add(m);
        }

        List<Map<String, Object>> salesOut = new ArrayList<>();
        for (int i = 0; i < Math.min(10, matchingSales.size()); i++) {
            salesOut.add(matchingSales.get(i).toJsonMap());
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("query", q);
        resp.put("normalizedQuery", normalizedQuery);
        resp.put("brand", brand);
        resp.put("category", category);
        resp.put("conditionApplied", targetCondition);
        resp.put("conditionLabel", conditionDisplayName(targetCondition));
        resp.put("conditionFactor", round2(conditionMultiplier(targetCondition)));
        resp.put("source", sourceLabel);
        resp.put("priceSource", val.priceSource);
        resp.put("cacheHit", !usedLiveApi && !scoredAll.isEmpty());
        resp.put("usedLiveApi", usedLiveApi);
        resp.put("soldCompsConfigured", soldCompsConfigured);
        resp.put("ebayConfigured", ebayConfigured);
        resp.put("freshCompsCount", scoredAll.size());
        resp.put("soldCount", val.soldCount);
        resp.put("activeCount", val.activeCount);
        resp.put("newSavedCount", newlySavedCount);
        resp.put("ttlDays", 7);
        resp.put("dbMode", compsDb.mode());

        // Core IQR-trimmed + condition-adjusted valuation fields
        resp.put("estimatedResalePrice", round2(val.estimatedResalePrice));
        resp.put("recommendedPrice", round2(val.estimatedResalePrice));
        resp.put("medianSoldPrice", round2(val.medianSoldPrice));
        resp.put("activeMedianPrice", round2(val.activeMedianPrice));
        resp.put("p25Price", round2(val.p25Price));
        resp.put("p75Price", round2(val.p75Price));
        resp.put("averageSoldPrice", round2(val.averageSoldPrice));
        resp.put("rawCount", val.rawCount);
        resp.put("sampleSize", val.sampleSize);
        resp.put("outliersRemoved", val.outliersRemoved);
        resp.put("mySalesMedian", round2(val.mySalesMedian));
        resp.put("mySalesCount", val.mySalesCount);
        resp.put("confidenceScore", val.confidenceScore);
        resp.put("confidenceLabel", val.confidenceLabel);
        resp.put("valuationNotes", val.notes);
        resp.put("platformBreakdown", val.platformBreakdown);
        resp.put("queriesTried", queriesTried);
        resp.put("sourcesChecked", sourcesChecked);

        if (!warnings.isEmpty()) {
            resp.put("warning", String.join(" | ", warnings));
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
                } catch (NumberFormatException ignored) {}
            }
            String normQ = isNonBlank(q) ? normalizeQuery(q) : null;
            List<SaleRecord> sales = compsDb.listSales(normQ, brand, limit);
            List<Map<String, Object>> salesJson = new ArrayList<>();
            long totalRevCents = 0L, totalNetCents = 0L, daysSum = 0L;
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
            if (contentType == null || contentType.isBlank()) contentType = "image/jpeg";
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
        if (path == null || path.equals("/")) path = "/index.html";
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
        exchange.getResponseHeaders().set("Content-Type", detectContentType(resolved.getFileName().toString()));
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
    // External API Clients: SoldComps (eBay/Poshmark/Mercari) & eBay Browse
    // -------------------------------------------------------------------------

    private static List<SoldCompRecord> fetchSoldCompsEbay(
            String keyword,
            String normalizedQuery,
            String brandHint,
            String categoryHint,
            String eraHint,
            String rnHint,
            String apiKey,
            long nowMs,
            boolean soldOnly,
            boolean exactMatch
    ) throws IOException {
        String endpoint = SOLDCOMPS_BASE_URL + "/v1/scrape"
                + "?keyword=" + URLEncoder.encode(keyword, StandardCharsets.UTF_8)
                + "&ebaySite=ebay.com"
                + "&count=60"
                + "&sold=" + (soldOnly ? "true" : "false")
                + "&exactMatch=" + (exactMatch ? "true" : "false");

        String resp = httpGetBearer(endpoint, apiKey, 25000);
        return parseMarketplaceItems(resp, "ebay", soldOnly ? "soldcomps" : "soldcomps_active",
                soldOnly ? "sold" : "active", keyword, normalizedQuery, brandHint, categoryHint, eraHint, rnHint, nowMs);
    }

    private static List<SoldCompRecord> fetchSoldCompsPoshmark(
            String keyword,
            String normalizedQuery,
            String brandHint,
            String categoryHint,
            String eraHint,
            String rnHint,
            String apiKey,
            long nowMs
    ) throws IOException {
        String endpoint = SOLDCOMPS_BASE_URL + "/v1/poshmark/sold"
                + "?keyword=" + URLEncoder.encode(keyword, StandardCharsets.UTF_8);
        String resp = httpGetBearer(endpoint, apiKey, 25000);
        return parseMarketplaceItems(resp, "poshmark", "soldcomps_poshmark", "sold",
                keyword, normalizedQuery, brandHint, categoryHint, eraHint, rnHint, nowMs);
    }

    private static List<SoldCompRecord> fetchSoldCompsMercari(
            String keyword,
            String normalizedQuery,
            String brandHint,
            String categoryHint,
            String eraHint,
            String rnHint,
            String apiKey,
            long nowMs
    ) throws IOException {
        String endpoint = SOLDCOMPS_BASE_URL + "/v1/mercari"
                + "?keyword=" + URLEncoder.encode(keyword, StandardCharsets.UTF_8)
                + "&status=sold";
        String resp = httpGetBearer(endpoint, apiKey, 25000);
        return parseMarketplaceItems(resp, "mercari", "soldcomps_mercari", "sold",
                keyword, normalizedQuery, brandHint, categoryHint, eraHint, rnHint, nowMs);
    }

    private static String httpGetBearer(String endpoint, String apiKey, int readTimeoutMs) throws IOException {
        URL url = URI.create(endpoint).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "ThriftScanPro/1.0");

        int status = conn.getResponseCode();
        String resp = readStream(status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (status < 200 || status >= 300) {
            throw new IOException("SoldComps HTTP " + status + ": " + truncate(resp, 240));
        }
        return resp;
    }

    private static List<SoldCompRecord> parseMarketplaceItems(
            String resp,
            String defaultPlatform,
            String sourceProvider,
            String defaultPriceType,
            String fallbackQuery,
            String normalizedQuery,
            String brandHint,
            String categoryHint,
            String eraHint,
            String rnHint,
            long nowMs
    ) {
        Object parsed = MiniJson.parse(resp);
        List<?> itemsList = extractItemsArray(parsed);
        if (itemsList == null || itemsList.isEmpty()) return Collections.emptyList();

        long expiresAt = nowMs + COMP_TTL_MS;
        List<SoldCompRecord> out = new ArrayList<>();

        for (Object obj : itemsList) {
            if (!(obj instanceof Map<?, ?> item)) continue;

            String title = firstNonBlank(asString(item.get("title"), null), fallbackQuery);
            String itemUrl = firstNonBlank(asString(item.get("url"), null), asString(item.get("itemUrl"), ""), "");
            String externalId = firstNonBlank(
                    asString(item.get("itemId"), null),
                    asString(item.get("external_id"), null),
                    asString(item.get("id"), null)
            );
            if (!isNonBlank(externalId)) {
                externalId = Integer.toHexString((defaultPlatform + "|" + title + "|" + itemUrl + "|" + asString(item.get("endedAt"), "")).hashCode());
            }

            // Support soldPrice (eBay sold), currentPrice (eBay active), price (Mercari/Poshmark), nested {value}
            long priceCents = parsePriceToCents(item.get("soldPrice"));
            if (priceCents <= 0) priceCents = parsePriceToCents(item.get("boaAcceptedPrice"));
            if (priceCents <= 0) priceCents = parsePriceToCents(item.get("price"));
            if (priceCents <= 0) priceCents = parsePriceToCents(item.get("currentPrice"));
            if (priceCents <= 0) priceCents = parsePriceToCents(item.get("totalPrice"));
            if (priceCents <= 0) continue;

            long shippingCents = Math.max(0L, parsePriceToCents(item.get("shippingPrice")));
            if (shippingCents == 0L) shippingCents = Math.max(0L, parsePriceToCents(item.get("shippingCost")));

            String platform = normalizePlatform(firstNonBlank(
                    asString(item.get("marketplace"), null),
                    asString(item.get("platform"), null),
                    defaultPlatform
            ));

            String condition = trimToNull(asString(item.get("condition"), null));
            String soldAt = firstNonBlank(
                    asString(item.get("endedAt"), null),
                    asString(item.get("soldAt"), null),
                    asString(item.get("soldDate"), null),
                    LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_LOCAL_DATE)
            );
            if (soldAt.length() > 10 && soldAt.contains("T")) soldAt = soldAt.substring(0, 10);

            String listingType = asString(item.get("listingType"), "");
            String statusStr = asString(item.get("status"), "").toLowerCase(Locale.ROOT);
            boolean bestOffer = Boolean.TRUE.equals(item.get("bestOfferAccepted")) && !Boolean.TRUE.equals(item.get("boaHydrated"));
            String buyingFormat = asString(item.get("buyingFormat"), "");
            String priceType;
            if ("active".equalsIgnoreCase(listingType) || "on_sale".equals(statusStr) || "active".equals(statusStr)) {
                priceType = "active";
            } else if (statusStr.contains("sold") || statusStr.contains("trading_completed")) {
                priceType = "sold";
            } else if (bestOffer) {
                priceType = "best_offer";
            } else if ("auction".equalsIgnoreCase(buyingFormat)) {
                priceType = "auction";
            } else {
                priceType = defaultPriceType;
            }

            String itemBrand = firstNonBlank(asString(item.get("brand"), null), inferBrand(title), brandHint);
            String itemCat = firstNonBlank(asString(item.get("categoryName"), null), asString(item.get("category"), null), inferCategory(title), categoryHint);
            String itemEra = firstNonBlank(extractEraTag(title), eraHint);
            String itemRn = firstNonBlank(extractRnCode(title), rnHint);
            String itemSize = firstNonBlank(asString(item.get("size"), null), extractSizeLabel(title));
            String itemStitch = extractStitchType(title);

            out.add(new SoldCompRecord(
                    0L, platform, externalId, title, normalizedQuery,
                    itemBrand, itemCat, itemSize, condition, itemEra,
                    itemRn, itemStitch, priceCents, shippingCents,
                    priceType, soldAt, sourceProvider, nowMs, expiresAt, itemUrl
            ));
        }
        return out;
    }

    private static List<?> extractItemsArray(Object parsed) {
        if (parsed instanceof Map<?, ?> map) {
            if (map.get("items") instanceof List<?> list) return list;
            if (map.get("listings") instanceof List<?> list) return list;
            if (map.get("results") instanceof List<?> list) return list;
            if (map.get("data") instanceof List<?> list) return list;
            if (map.get("data") instanceof Map<?, ?> dMap) return extractItemsArray(dMap);
        } else if (parsed instanceof List<?> list) {
            return list;
        }
        return null;
    }

    private static List<SoldCompRecord> fetchEbayBrowseComps(
            String query,
            String normalizedQuery,
            String brandHint,
            String categoryHint,
            String eraHint,
            String rnHint,
            long nowMs
    ) throws IOException {
        String rawJson = searchEbayBrowse(query, 25);
        Map<String, Object> parsed = parseJsonObject(rawJson);
        Object summaries = parsed.get("itemSummaries");
        if (!(summaries instanceof List<?> list) || list.isEmpty()) return Collections.emptyList();

        long expiresAt = nowMs + COMP_TTL_MS;
        String today = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_LOCAL_DATE);
        List<SoldCompRecord> out = new ArrayList<>();

        for (Object obj : list) {
            if (!(obj instanceof Map<?, ?> it)) continue;
            String title = firstNonBlank(asString(it.get("title"), null), query);
            String extId = firstNonBlank(asString(it.get("itemId"), null), asString(it.get("legacyItemId"), null));
            String url = firstNonBlank(asString(it.get("itemWebUrl"), null), "");
            if (!isNonBlank(extId)) extId = "b_" + Integer.toHexString((title + "|" + url).hashCode());

            long priceCents = parsePriceToCents(it.get("price"));
            if (priceCents <= 0) continue;

            long shipCents = 0L;
            if (it.get("shippingOptions") instanceof List<?> opts && !opts.isEmpty() && opts.get(0) instanceof Map<?, ?> so) {
                shipCents = Math.max(0L, parsePriceToCents(so.get("shippingCost")));
            }
            String condition = trimToNull(asString(it.get("condition"), null));
            String itemBrand = firstNonBlank(inferBrand(title), brandHint);
            String itemCat = firstNonBlank(inferCategory(title), categoryHint);
            String itemEra = firstNonBlank(extractEraTag(title), eraHint);
            String itemRn = firstNonBlank(extractRnCode(title), rnHint);
            String itemSize = extractSizeLabel(title);

            out.add(new SoldCompRecord(
                    0L, "ebay", extId, title, normalizedQuery,
                    itemBrand, itemCat, itemSize, condition, itemEra,
                    itemRn, extractStitchType(title), priceCents, shipCents,
                    "active", today, "ebay_browse", nowMs, expiresAt, url
            ));
        }
        return out;
    }

    private static boolean isEbayConfigured() {
        return isNonBlank(System.getenv("EBAY_CLIENT_ID")) && isNonBlank(System.getenv("EBAY_CLIENT_SECRET"));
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
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Authorization", "Basic " + basicAuth);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");

        try (OutputStream os = conn.getOutputStream()) {
            os.write(form.getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new IOException("eBay OAuth HTTP " + code + ": " + truncate(resp, 200));
        }

        Map<String, Object> map = parseJsonObject(resp);
        String token = asString(map.get("access_token"), null);
        if (!isNonBlank(token)) throw new IOException("No access_token in eBay OAuth response");
        long expiresInSec = Math.round(asDouble(map.get("expires_in"), 7200.0));
        cachedEbayToken = token;
        cachedEbayTokenExpiry = now + (expiresInSec * 1000L);
        return cachedEbayToken;
    }

    private static String searchEbayBrowse(String query, int limit) throws IOException {
        String token = getEbayAppToken();
        String endpoint = "https://api.ebay.com/buy/browse/v1/item_summary/search?q=" +
                URLEncoder.encode(query, StandardCharsets.UTF_8) + "&limit=" + Math.max(1, Math.min(50, limit));

        URL url = URI.create(endpoint).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-EBAY-C-MARKETPLACE-ID", "EBAY_US");

        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new IOException("eBay Browse HTTP " + code + ": " + truncate(resp, 200));
        }
        return resp;
    }

    private static String searchEbayByImage(String base64Image) throws IOException {
        String token = getEbayAppToken();
        String endpoint = "https://api.ebay.com/buy/browse/v1/item_summary/search_by_image?limit=12";
        String payload = "{\"image\":\"" + escapeJson(base64Image) + "\"}";

        URL url = URI.create(endpoint).toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-EBAY-C-MARKETPLACE-ID", "EBAY_US");
        conn.setRequestProperty("Content-Type", "application/json");

        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            throw new IOException("eBay searchByImage HTTP " + code + ": " + truncate(resp, 200));
        }
        return resp;
    }

    // -------------------------------------------------------------------------
    // Condition-Adjusted & Confidence-Weighted Valuation Engine
    // -------------------------------------------------------------------------

    private static String normalizeConditionBucket(String raw) {
        if (!isNonBlank(raw)) return "good";
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.equals("new") || lower.contains("brand new") || lower.contains("nwt") || lower.contains("with tags") || lower.contains("deadstock") || lower.contains("sealed")) {
            return "new";
        }
        if (lower.equals("like_new") || lower.equals("excellent") || lower.contains("like new") || lower.contains("nwot")
                || lower.contains("without tags") || lower.contains("open box") || lower.contains("mint") || lower.contains("euc")) {
            return "like_new";
        }
        if (lower.equals("poor") || lower.equals("flawed") || lower.contains("for parts") || lower.contains("damaged")
                || lower.contains("hole") || lower.contains("rip") || lower.contains("broken") || lower.contains("poor")) {
            return "poor";
        }
        if (lower.equals("fair") || lower.contains("fair") || lower.contains("acceptable") || lower.contains("worn")
                || lower.contains("stain") || lower.contains("fade") || lower.contains("distressed")) {
            return "fair";
        }
        return "good";
    }

    private static String conditionDisplayName(String bucket) {
        return switch (bucket) {
            case "new" -> "New / NWT";
            case "like_new" -> "Like New / Excellent";
            case "fair" -> "Fair / Worn";
            case "poor" -> "Flawed / Poor";
            default -> "Good / Pre-Owned";
        };
    }

    private static double conditionMultiplier(String bucket) {
        return switch (bucket) {
            case "new" -> 1.35;
            case "like_new" -> 1.15;
            case "fair" -> 0.80;
            case "poor" -> 0.60;
            default -> 1.00;
        };
    }

    private static double adjustPriceForCondition(double rawPrice, String compConditionLabel, String targetBucket, String priceType) {
        if (rawPrice <= 0) return 0.0;
        // Unhydrated Best Offer sales list asking price (upper bound); apply mild realism discount
        double realizedPrice = "best_offer".equalsIgnoreCase(priceType) ? rawPrice * 0.90 : rawPrice;
        String compBucket = normalizeConditionBucket(compConditionLabel);
        double ratio = conditionMultiplier(targetBucket) / conditionMultiplier(compBucket);
        double clamped = Math.max(0.55, Math.min(1.85, ratio));
        return realizedPrice * clamped;
    }

    private static ValuationResult computeValuation(List<ScoredComp> scoredComps, List<SaleRecord> mySales, String targetCondition) {
        ValuationResult res = new ValuationResult();
        res.rawCount = scoredComps.size();

        List<Double> soldAdjusted = new ArrayList<>();
        List<WeightedPrice> soldWeighted = new ArrayList<>();
        List<Double> activeAdjusted = new ArrayList<>();
        Map<String, List<Double>> byPlatformSold = new LinkedHashMap<>();
        Map<String, List<Double>> byPlatformActive = new LinkedHashMap<>();
        double relSum = 0.0;
        int exactCondMatches = 0;

        for (ScoredComp sc : scoredComps) {
            SoldCompRecord c = sc.comp;
            double landed = (c.soldPriceCents + Math.max(0L, c.shippingCents)) / 100.0;
            if (landed <= 0) continue;
            double adj = adjustPriceForCondition(landed, c.conditionLabel, targetCondition, c.priceType);
            boolean isActive = "active".equalsIgnoreCase(c.priceType);
            if (normalizeConditionBucket(c.conditionLabel).equals(targetCondition)) exactCondMatches++;
            relSum += sc.relevance;

            if (isActive) {
                activeAdjusted.add(adj);
                byPlatformActive.computeIfAbsent(c.platform, k -> new ArrayList<>()).add(adj);
            } else {
                soldAdjusted.add(adj);
                soldWeighted.add(new WeightedPrice(adj, sc.relevance));
                byPlatformSold.computeIfAbsent(c.platform, k -> new ArrayList<>()).add(adj);
            }
        }

        res.soldCount = soldAdjusted.size();
        res.activeCount = activeAdjusted.size();

        // Sold IQR trim
        Collections.sort(soldAdjusted);
        List<Double> soldTrimmed = trimOutliersIqr(soldAdjusted);
        res.sampleSize = soldTrimmed.size();
        res.outliersRemoved = Math.max(0, soldAdjusted.size() - soldTrimmed.size());

        double soldMinKeep = soldTrimmed.isEmpty() ? 0 : soldTrimmed.get(0);
        double soldMaxKeep = soldTrimmed.isEmpty() ? 0 : soldTrimmed.get(soldTrimmed.size() - 1);

        if (!soldTrimmed.isEmpty()) {
            res.medianSoldPrice = percentile(soldTrimmed, 0.50);
            res.p25Price = percentile(soldTrimmed, 0.25);
            res.p75Price = percentile(soldTrimmed, 0.75);
            double sum = 0.0;
            for (double v : soldTrimmed) sum += v;
            res.averageSoldPrice = sum / soldTrimmed.size();
        }

        // Relevance-weighted sold median (inliers only)
        List<WeightedPrice> soldInliers = new ArrayList<>();
        for (WeightedPrice wp : soldWeighted) {
            if (wp.price >= soldMinKeep - 0.01 && wp.price <= soldMaxKeep + 0.01) {
                soldInliers.add(wp);
            }
        }
        double weightedSoldMedian = soldInliers.isEmpty() ? res.medianSoldPrice : weightedMedian(soldInliers);

        // Active IQR trim
        Collections.sort(activeAdjusted);
        List<Double> activeTrimmed = trimOutliersIqr(activeAdjusted);
        if (!activeTrimmed.isEmpty()) {
            res.activeMedianPrice = percentile(activeTrimmed, 0.50);
        }

        // Personal sales
        if (mySales != null && !mySales.isEmpty()) {
            List<Double> myPrices = new ArrayList<>();
            for (SaleRecord s : mySales) {
                if (s.grossSaleCents > 0) myPrices.add(s.grossSaleCents / 100.0);
            }
            Collections.sort(myPrices);
            res.mySalesCount = myPrices.size();
            if (!myPrices.isEmpty()) res.mySalesMedian = percentile(myPrices, 0.50);
        }

        // Platform breakdown (sold prioritized; include active count too)
        Set<String> allPlats = new LinkedHashSet<>();
        allPlats.addAll(byPlatformSold.keySet());
        allPlats.addAll(byPlatformActive.keySet());
        for (String plat : allPlats) {
            List<Double> sVals = byPlatformSold.getOrDefault(plat, Collections.emptyList());
            List<Double> aVals = byPlatformActive.getOrDefault(plat, Collections.emptyList());
            Map<String, Object> pm = new LinkedHashMap<>();
            if (!sVals.isEmpty()) {
                List<Double> sorted = new ArrayList<>(sVals);
                Collections.sort(sorted);
                List<Double> trimmed = trimOutliersIqr(sorted);
                double sum = 0.0;
                for (double v : trimmed) sum += v;
                pm.put("type", "sold");
                pm.put("count", sVals.size());
                pm.put("activeCount", aVals.size());
                pm.put("median", round2(percentile(trimmed, 0.50)));
                pm.put("average", round2(trimmed.isEmpty() ? 0.0 : sum / trimmed.size()));
            } else {
                List<Double> sorted = new ArrayList<>(aVals);
                Collections.sort(sorted);
                List<Double> trimmed = trimOutliersIqr(sorted);
                double sum = 0.0;
                for (double v : trimmed) sum += v;
                pm.put("type", "active");
                pm.put("count", aVals.size());
                pm.put("activeCount", aVals.size());
                pm.put("median", round2(percentile(trimmed, 0.50)));
                pm.put("average", round2(trimmed.isEmpty() ? 0.0 : sum / trimmed.size()));
            }
            res.platformBreakdown.put(plat, pm);
        }

        // Blended estimated resale price
        double activeAskDiscount = 0.80; // Asking prices typically sell ~20% lower than median active ask
        double discountedActive = res.activeMedianPrice * activeAskDiscount;

        if (res.mySalesCount >= 3 && res.mySalesMedian > 0) {
            res.estimatedResalePrice = weightedSoldMedian > 0
                    ? (res.mySalesMedian * 0.65) + (weightedSoldMedian * 0.35)
                    : res.mySalesMedian;
            res.priceSource = "my_sales";
            res.notes.add("Anchored to " + res.mySalesCount + " of your past real sales");
        } else if (res.sampleSize >= 3) {
            res.estimatedResalePrice = weightedSoldMedian;
            res.priceSource = "sold_iqr";
            res.notes.add("Based on " + res.sampleSize + " IQR-trimmed sold comps (" + conditionDisplayName(targetCondition) + ")");
        } else if (res.sampleSize >= 1 && !activeTrimmed.isEmpty()) {
            res.estimatedResalePrice = (weightedSoldMedian * 0.70) + (discountedActive * 0.30);
            res.priceSource = "blended_sold_active";
            res.notes.add("Blended " + res.sampleSize + " sold + " + activeTrimmed.size() + " active (×0.80)");
        } else if (res.sampleSize >= 1) {
            res.estimatedResalePrice = weightedSoldMedian;
            res.priceSource = "sold_thin";
            res.notes.add("Thin sample (" + res.sampleSize + " sold comp" + (res.sampleSize == 1 ? "" : "s") + ")");
        } else if (!activeTrimmed.isEmpty()) {
            res.estimatedResalePrice = discountedActive;
            res.p25Price = percentile(activeTrimmed, 0.25) * activeAskDiscount;
            res.p75Price = percentile(activeTrimmed, 0.75) * activeAskDiscount;
            res.priceSource = "active_estimate";
            res.notes.add("Estimated from " + activeTrimmed.size() + " active listings (×0.80 ask-to-sold factor)");
        } else {
            res.estimatedResalePrice = 0.0;
            res.priceSource = "none";
            res.notes.add("No sold or active comps found yet");
        }

        // Confidence score (0-100)
        int conf = 0;
        if (res.mySalesCount >= 3) conf += 35;
        else if (res.mySalesCount >= 1) conf += 15;

        if (res.sampleSize >= 20) conf += 45;
        else if (res.sampleSize >= 10) conf += 38;
        else if (res.sampleSize >= 5) conf += 30;
        else if (res.sampleSize >= 1) conf += 15;
        else if (!activeTrimmed.isEmpty()) conf += Math.min(28, 12 + activeTrimmed.size() * 2);

        // Cross-platform bonus
        int platCount = byPlatformSold.size();
        if (platCount >= 3) conf += 15;
        else if (platCount == 2) conf += 10;
        else if (platCount == 1) conf += 4;

        // IQR tightness bonus / penalty
        if (res.sampleSize >= 4 && res.medianSoldPrice > 0) {
            double spreadRatio = (res.p75Price - res.p25Price) / res.medianSoldPrice;
            if (spreadRatio <= 0.35) conf += 15;
            else if (spreadRatio <= 0.60) conf += 8;
            else if (spreadRatio > 1.10) conf -= 8;
        }

        // Relevance & condition match bonus
        if (!scoredComps.isEmpty()) {
            double avgRel = relSum / scoredComps.size();
            conf += (int) Math.round(avgRel * 15.0);
            if ((double) exactCondMatches / scoredComps.size() >= 0.40) conf += 5;
        }

        res.confidenceScore = Math.max(0, Math.min(100, conf));
        res.confidenceLabel = res.confidenceScore >= 75 ? "High"
                : (res.confidenceScore >= 45 ? "Medium" : "Low");
        return res;
    }

    private static double weightedMedian(List<WeightedPrice> items) {
        if (items.isEmpty()) return 0.0;
        items.sort((a, b) -> Double.compare(a.price, b.price));
        double totalWeight = 0.0;
        for (WeightedPrice wp : items) totalWeight += Math.max(0.05, wp.weight);
        double half = totalWeight / 2.0;
        double cum = 0.0;
        for (WeightedPrice wp : items) {
            cum += Math.max(0.05, wp.weight);
            if (cum >= half) return wp.price;
        }
        return items.get(items.size() - 1).price;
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
                if (v >= lower && v <= upper) filtered.add(v);
            }
            if (!filtered.isEmpty()) return filtered;
        }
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
    // Query Cascade, Stemming & Relevance Scoring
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
            if (tok.isEmpty() || NOISE_WORDS.contains(tok)) continue;
            if (!kept.contains(tok)) kept.add(tok);
            if (kept.size() >= 8) break;
        }
        return kept.isEmpty() ? cleaned : String.join(" ", kept);
    }

    private static List<String> buildQueryCascade(String rawQuery, String brand, String category) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        String clean = normalizeQuery(rawQuery);
        if (isNonBlank(clean)) {
            out.add(clean);
            String[] words = clean.split(" ");
            // Drop era/rn/color noise if > 4 words
            if (words.length > 4) {
                List<String> compact = new ArrayList<>();
                for (String w : words) {
                    if (w.matches("(?i)(90s|80s|70s|y2k|2000s|00s|vintage|vtg|modern|rn\\d+)")) continue;
                    compact.add(w);
                    if (compact.size() == 4) break;
                }
                if (compact.size() >= 2) out.add(String.join(" ", compact));
            }
            // Keep first 3 meaningful words (+ garment noun if dropped)
            if (words.length >= 3) {
                String noun = findGarmentNoun(words);
                List<String> shorter = new ArrayList<>();
                shorter.add(words[0]);
                if (!words[1].equalsIgnoreCase(noun)) shorter.add(words[1]);
                if (noun != null && !shorter.contains(noun)) shorter.add(noun);
                else if (words.length >= 3 && shorter.size() < 3) shorter.add(words[2]);
                out.add(String.join(" ", shorter));
            }
        }
        if (isNonBlank(brand) && isNonBlank(category)) {
            out.add((brand + " " + category).toLowerCase(Locale.ROOT).trim());
        } else if (isNonBlank(brand)) {
            String[] words = clean.split(" ");
            String noun = findGarmentNoun(words);
            if (noun != null) out.add((brand + " " + noun).toLowerCase(Locale.ROOT).trim());
        }
        List<String> list = new ArrayList<>(out);
        return list.size() > 3 ? list.subList(0, 3) : list;
    }

    private static String findGarmentNoun(String[] words) {
        for (String w : words) {
            String s = stemToken(w);
            if (GARMENT_NOUNS.contains(w.toLowerCase(Locale.ROOT)) || GARMENT_NOUNS.contains(s)) {
                return w;
            }
        }
        return null;
    }

    private static String stemToken(String tok) {
        String t = tok.toLowerCase(Locale.ROOT);
        if (t.equals("t-shirt") || t.equals("tshirt") || t.equals("tees")) return "tee";
        if (t.equals("shirts")) return "shirt";
        if (t.equals("hoodies")) return "hoodie";
        if (t.equals("jackets")) return "jacket";
        if (t.equals("sweaters")) return "sweater";
        if (t.equals("sneakers")) return "sneaker";
        if (t.equals("shoes")) return "shoe";
        if (t.equals("boots")) return "boot";
        if (t.length() > 4 && t.endsWith("s") && !t.endsWith("ss")) return t.substring(0, t.length() - 1);
        return t;
    }

    private static List<String> tokenize(String text) {
        if (!isNonBlank(text)) return Collections.emptyList();
        String norm = normalizeQuery(text);
        List<String> out = new ArrayList<>();
        for (String tok : norm.split(" ")) {
            if (tok.length() >= 2) {
                String stemmed = stemToken(tok);
                if (!out.contains(stemmed)) out.add(stemmed);
            }
        }
        return out;
    }

    private static double scoreComp(
            SoldCompRecord c,
            String normalizedQuery,
            String brand,
            String category,
            String eraTag,
            String rnCode
    ) {
        double score = 0.0;
        if (isNonBlank(rnCode) && isNonBlank(c.rnCode) && c.rnCode.equalsIgnoreCase(rnCode)) {
            score += 0.60;
        }
        if (isNonBlank(normalizedQuery) && normalizedQuery.equalsIgnoreCase(c.normalizedQuery)) {
            score += 0.45;
        }
        if (isNonBlank(brand) && isNonBlank(c.brand) && c.brand.equalsIgnoreCase(brand)) {
            score += 0.25;
        }
        if (isNonBlank(category) && isNonBlank(c.category)
                && stemToken(c.category).equalsIgnoreCase(stemToken(category))) {
            score += 0.18;
        }
        if (isNonBlank(eraTag) && isNonBlank(c.eraTag) && c.eraTag.equalsIgnoreCase(eraTag)) {
            score += 0.10;
        }

        List<String> qTokens = tokenize(normalizedQuery);
        if (!qTokens.isEmpty()) {
            String hay = (nullToEmpty(c.title) + " " + nullToEmpty(c.brand) + " "
                    + nullToEmpty(c.category) + " " + nullToEmpty(c.eraTag) + " "
                    + nullToEmpty(c.normalizedQuery)).toLowerCase(Locale.ROOT);
            int hits = 0;
            for (String tok : qTokens) {
                if (hay.contains(tok)) hits++;
            }
            score += 0.50 * ((double) hits / qTokens.size());
        }
        return Math.min(1.0, score);
    }

    private static boolean saleMatchesFilter(SaleRecord s, String normalizedQuery, List<String> tokens, String brand) {
        if (!isNonBlank(normalizedQuery) && !isNonBlank(brand)) return true;
        String haystack = (nullToEmpty(s.title) + " " + nullToEmpty(s.brand) + " " + nullToEmpty(s.eraTag))
                .toLowerCase(Locale.ROOT);
        if (isNonBlank(brand) && isNonBlank(s.brand) && s.brand.equalsIgnoreCase(brand) && tokens.isEmpty()) {
            return true;
        }
        if (!tokens.isEmpty()) {
            int matched = 0;
            for (String tok : tokens) {
                if (haystack.contains(tok)) matched++;
            }
            return matched >= Math.min(tokens.size(), Math.max(1, (int) Math.ceil(tokens.size() * 0.5)));
        }
        return false;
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
                {"gap", "Gap"}, {"under armour", "Under Armour"}, {"new balance", "New Balance"},
                {"sony", "Sony"}, {"apple", "Apple"}, {"nintendo", "Nintendo"}, {"canon", "Canon"},
                {"bose", "Bose"}, {"seiko", "Seiko"}, {"oakley", "Oakley"}, {"birkenstock", "Birkenstock"},
                {"dr. martens", "Dr. Martens"}, {"doc martens", "Dr. Martens"}, {"vans", "Vans"},
                {"converse", "Converse"}, {"timberland", "Timberland"}, {"burberry", "Burberry"},
                {"gucci", "Gucci"}, {"coach", "Coach"}, {"yeti", "YETI"}, {"stanley", "Stanley"}
        };
        for (String[] pair : brands) {
            if (lower.contains(pair[0])) return pair[1];
        }
        return null;
    }

    private static String inferCategory(String text) {
        if (!isNonBlank(text)) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String tok : lower.replaceAll("[^a-z0-9\\s-]", " ").split("\\s+")) {
            if (GARMENT_NOUNS.contains(tok) || GARMENT_NOUNS.contains(stemToken(tok))) {
                String s = stemToken(tok);
                if (s.equals("tee") || s.equals("t-shirt")) return "T-Shirt";
                return s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1);
            }
        }
        return null;
    }

    private static String extractRnCode(String text) {
        if (!isNonBlank(text)) return null;
        Matcher m = RN_PATTERN.matcher(text);
        if (m.find()) return "RN" + m.group(1);
        Matcher sm = STYLE_CODE_PATTERN.matcher(text);
        return sm.find() ? sm.group(1) : null;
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

    private static List<SoldCompRecord> dedupeList(List<SoldCompRecord> in) {
        Map<String, SoldCompRecord> map = new LinkedHashMap<>();
        for (SoldCompRecord c : in) map.put(c.uniqueKey(), c);
        return new ArrayList<>(map.values());
    }

    private static int countUnique(List<SoldCompRecord> in) {
        Set<String> keys = new HashSet<>();
        for (SoldCompRecord c : in) keys.add(c.uniqueKey());
        return keys.size();
    }

    private static int countByType(Iterable<SoldCompRecord> comps, boolean activeOnly) {
        int count = 0;
        for (SoldCompRecord c : comps) {
            boolean isAct = "active".equalsIgnoreCase(c.priceType);
            if (isAct == activeOnly) count++;
        }
        return count;
    }

    private static boolean hasFatalAuthOrQuotaError(List<String> warnings) {
        for (String w : warnings) {
            if (w != null && (w.contains("HTTP 401") || w.contains("quota_exceeded"))) return true;
        }
        return false;
    }

    private static Map<String, Object> sourceStatus(String name, String status, int count, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("status", status);
        m.put("count", count);
        m.put("detail", detail != null ? detail : "");
        return m;
    }

    // -------------------------------------------------------------------------
    // Data Models & CompsDatabase DAO (SQLite JDBC + JSON-Lines Fallback)
    // -------------------------------------------------------------------------

    static class ScoredComp {
        final SoldCompRecord comp;
        final double relevance;
        ScoredComp(SoldCompRecord comp, double relevance) {
            this.comp = comp;
            this.relevance = relevance;
        }
    }

    static class WeightedPrice {
        final double price;
        final double weight;
        WeightedPrice(double price, double weight) {
            this.price = price;
            this.weight = weight;
        }
    }

    static class PlatformFetchResult {
        final String name;
        final List<SoldCompRecord> items;
        final String error;
        final String detail;
        PlatformFetchResult(String name, List<SoldCompRecord> items, String error, String detail) {
            this.name = name;
            this.items = items;
            this.error = error;
            this.detail = detail;
        }
    }

    static class ValuationResult {
        double estimatedResalePrice;
        double medianSoldPrice;
        double activeMedianPrice;
        double p25Price;
        double p75Price;
        double averageSoldPrice;
        int rawCount;
        int sampleSize;
        int soldCount;
        int activeCount;
        int outliersRemoved;
        double mySalesMedian;
        int mySalesCount;
        int confidenceScore;
        String confidenceLabel = "Low";
        String priceSource = "none";
        List<String> notes = new ArrayList<>();
        Map<String, Object> platformBreakdown = new LinkedHashMap<>();
    }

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

        String uniqueKey() { return platform + "|" + externalId; }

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
                    Math.round(asDouble(m.get("id"), 0.0)), compId,
                    asString(m.get("platform"), "ebay"), asString(m.get("title"), ""),
                    trimToNull(asString(m.get("brand"), null)), trimToNull(asString(m.get("era_tag"), null)),
                    Math.round(asDouble(m.get("buy_cost_cents"), 0.0)),
                    Math.round(asDouble(m.get("gross_sale_cents"), 0.0)),
                    Math.round(asDouble(m.get("platform_fees_cents"), 0.0)),
                    Math.round(asDouble(m.get("shipping_cost_cents"), 0.0)),
                    Math.round(asDouble(m.get("net_profit_cents"), 0.0)),
                    days, asString(m.get("sold_at"), "")
            );
        }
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
        List<SoldCompRecord> findFreshComps(String normalizedQuery, String brand, String category, String eraTag, String rnCode, long nowMs, boolean includeExpired);
        SaleRecord insertSale(SaleRecord sale);
        List<SaleRecord> listSales(String normalizedQuery, String brand, int limit);
        DbStats getStats(long nowMs);
    }

    static class SqliteCompsDao implements CompsDao {
        private final Path dbPath;
        private final String jdbcUrl;

        SqliteCompsDao(Path dbPath) throws SQLException {
            this.dbPath = dbPath;
            this.jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath().toString();
            initSchema();
        }

        private Connection open() throws SQLException { return DriverManager.getConnection(jdbcUrl); }

        private void initSchema() throws SQLException {
            try (Connection conn = open(); Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL;");
                st.execute("PRAGMA foreign_keys=ON;");
                st.execute("CREATE TABLE IF NOT EXISTS platforms ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "slug TEXT NOT NULL UNIQUE,"
                        + "display_name TEXT NOT NULL)");
                st.execute("CREATE TABLE IF NOT EXISTS sold_comps ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "platform TEXT NOT NULL REFERENCES platforms(slug),"
                        + "external_id TEXT NOT NULL,"
                        + "title TEXT NOT NULL,"
                        + "normalized_query TEXT NOT NULL,"
                        + "brand TEXT, category TEXT, size_label TEXT, condition_label TEXT,"
                        + "era_tag TEXT, rn_code TEXT, stitch_type TEXT,"
                        + "sold_price_cents INTEGER NOT NULL,"
                        + "shipping_cents INTEGER NOT NULL DEFAULT 0,"
                        + "price_type TEXT NOT NULL DEFAULT 'sold',"
                        + "sold_at TEXT,"
                        + "source_provider TEXT NOT NULL DEFAULT 'soldcomps',"
                        + "fetched_at INTEGER NOT NULL,"
                        + "expires_at INTEGER NOT NULL,"
                        + "url TEXT,"
                        + "UNIQUE(platform, external_id))");
                st.execute("CREATE INDEX IF NOT EXISTS idx_sold_comps_lookup ON sold_comps (brand, category, era_tag, normalized_query)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_sold_comps_expires ON sold_comps (expires_at)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_sold_comps_rn ON sold_comps (rn_code)");
                st.execute("CREATE TABLE IF NOT EXISTS my_sales ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "comp_id INTEGER,"
                        + "platform TEXT NOT NULL REFERENCES platforms(slug),"
                        + "title TEXT NOT NULL, brand TEXT, era_tag TEXT,"
                        + "buy_cost_cents INTEGER NOT NULL DEFAULT 0,"
                        + "gross_sale_cents INTEGER NOT NULL,"
                        + "platform_fees_cents INTEGER NOT NULL DEFAULT 0,"
                        + "shipping_cost_cents INTEGER NOT NULL DEFAULT 0,"
                        + "net_profit_cents INTEGER NOT NULL,"
                        + "days_to_sell INTEGER, sold_at TEXT)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_my_sales_lookup ON my_sales (brand, era_tag, sold_at)");
            }
            seedPlatforms();
        }

        private void seedPlatforms() throws SQLException {
            String[][] seeds = {
                    {"ebay", "eBay"}, {"poshmark", "Poshmark"}, {"depop", "Depop"},
                    {"mercari", "Mercari"}, {"grailed", "Grailed"}
            };
            try (Connection conn = open();
                 PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO platforms (slug, display_name) VALUES (?, ?)")) {
                for (String[] row : seeds) {
                    ps.setString(1, row[0]);
                    ps.setString(2, row[1]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        @Override public String mode() { return "sqlite"; }
        @Override public String location() { return dbPath.toString(); }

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
                    + "sold_price_cents=excluded.sold_price_cents, shipping_cents=excluded.shipping_cents, "
                    + "price_type=excluded.price_type, sold_at=excluded.sold_at, "
                    + "source_provider=excluded.source_provider, "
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
                String normalizedQuery, String brand, String category, String eraTag, String rnCode,
                long nowMs, boolean includeExpired
        ) {
            List<String> tokens = tokenize(normalizedQuery);
            List<SoldCompRecord> results = new ArrayList<>();
            StringBuilder sql = new StringBuilder("SELECT * FROM sold_comps WHERE sold_price_cents > 0");
            List<Object> params = new ArrayList<>();
            if (!includeExpired) {
                sql.append(" AND expires_at > ?");
                params.add(nowMs);
            }
            List<String> orClauses = new ArrayList<>();
            if (isNonBlank(normalizedQuery)) {
                orClauses.add("LOWER(normalized_query) = ?");
                params.add(normalizedQuery.toLowerCase(Locale.ROOT));
            }
            if (isNonBlank(rnCode)) {
                orClauses.add("LOWER(rn_code) = ?");
                params.add(rnCode.toLowerCase(Locale.ROOT));
            }
            if (isNonBlank(brand)) {
                orClauses.add("LOWER(brand) = ?");
                params.add(brand.toLowerCase(Locale.ROOT));
            }
            for (int i = 0; i < Math.min(2, tokens.size()); i++) {
                orClauses.add("LOWER(title) LIKE ?");
                params.add("%" + tokens.get(i).toLowerCase(Locale.ROOT) + "%");
            }
            if (!orClauses.isEmpty()) {
                sql.append(" AND (").append(String.join(" OR ", orClauses)).append(")");
            }
            sql.append(" ORDER BY sold_at DESC, fetched_at DESC LIMIT 300");

            try (Connection conn = open(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    Object p = params.get(i);
                    if (p instanceof Long l) ps.setLong(i + 1, l);
                    else ps.setString(i + 1, String.valueOf(p));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) results.add(mapCompRow(rs));
                }
            } catch (SQLException ex) {
                System.err.println("SQLite findFreshComps error: " + ex.getMessage());
            }
            return results;
        }

        private SoldCompRecord mapCompRow(ResultSet rs) throws SQLException {
            return new SoldCompRecord(
                    rs.getLong("id"), rs.getString("platform"), rs.getString("external_id"),
                    rs.getString("title"), rs.getString("normalized_query"), rs.getString("brand"),
                    rs.getString("category"), rs.getString("size_label"), rs.getString("condition_label"),
                    rs.getString("era_tag"), rs.getString("rn_code"), rs.getString("stitch_type"),
                    rs.getLong("sold_price_cents"), rs.getLong("shipping_cents"), rs.getString("price_type"),
                    rs.getString("sold_at"), rs.getString("source_provider"), rs.getLong("fetched_at"),
                    rs.getLong("expires_at"), rs.getString("url")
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
                if (s.compId != null) ps.setLong(1, s.compId); else ps.setNull(1, java.sql.Types.INTEGER);
                ps.setString(2, s.platform);
                ps.setString(3, s.title);
                ps.setString(4, s.brand);
                ps.setString(5, s.eraTag);
                ps.setLong(6, s.buyCostCents);
                ps.setLong(7, s.grossSaleCents);
                ps.setLong(8, s.platformFeesCents);
                ps.setLong(9, s.shippingCostCents);
                ps.setLong(10, s.netProfitCents);
                if (s.daysToSell != null) ps.setInt(11, s.daysToSell); else ps.setNull(11, java.sql.Types.INTEGER);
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
                    while (rs.next()) stats.platforms.put(rs.getString(1), rs.getLong(2));
                }
                try (ResultSet rs = st.executeQuery(
                        "SELECT brand, COUNT(*) AS cnt FROM sold_comps WHERE brand IS NOT NULL AND brand != '' "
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
            Files.write(platformsFile, List.of(
                    "{\"slug\":\"ebay\",\"display_name\":\"eBay\"}",
                    "{\"slug\":\"poshmark\",\"display_name\":\"Poshmark\"}",
                    "{\"slug\":\"depop\",\"display_name\":\"Depop\"}",
                    "{\"slug\":\"mercari\",\"display_name\":\"Mercari\"}",
                    "{\"slug\":\"grailed\",\"display_name\":\"Grailed\"}"
            ), StandardCharsets.UTF_8);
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
                            SoldCompRecord c = SoldCompRecord.fromStorageMap(parseJsonObject(line));
                            if (c.id <= 0) c.id = nextCompId.getAndIncrement();
                            else if (c.id >= nextCompId.get()) nextCompId.set(c.id + 1);
                            compsByKey.put(c.uniqueKey(), c);
                            indexComp(c);
                        } catch (Exception ignored) {}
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
                            SaleRecord s = SaleRecord.fromStorageMap(parseJsonObject(line));
                            if (s.id <= 0) s.id = nextSaleId.getAndIncrement();
                            else if (s.id >= nextSaleId.get()) nextSaleId.set(s.id + 1);
                            sales.add(s);
                        } catch (Exception ignored) {}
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

        @Override public String mode() { return "jsonl"; }
        @Override public String location() { return compsFile.toString(); }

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
                String normalizedQuery, String brand, String category, String eraTag, String rnCode,
                long nowMs, boolean includeExpired
        ) {
            List<SoldCompRecord> out = new ArrayList<>();
            for (SoldCompRecord c : compsByKey.values()) {
                if (c.soldPriceCents <= 0) continue;
                if (!includeExpired && c.expiresAt <= nowMs) continue;
                if (scoreComp(c, normalizedQuery, brand, category, eraTag, rnCode) >= 0.25) {
                    out.add(c);
                }
            }
            return out;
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
                if (isNonBlank(c.brand)) brandCounts.merge(c.brand, 1L, Long::sum);
            }
            for (SaleRecord s : sales) stats.totalNetProfitCents += s.netProfitCents;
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
            return p.readValue();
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
            pos++;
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
            pos++;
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
            pos++;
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
                                try { sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16)); } catch (NumberFormatException ignored) {}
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
            if (obj == null) sb.append("null");
            else if (obj instanceof String str) sb.append('"').append(escapeJson(str)).append('"');
            else if (obj instanceof Boolean || obj instanceof Integer || obj instanceof Long) sb.append(obj);
            else if (obj instanceof Double d) {
                if (d.isNaN() || d.isInfinite()) sb.append("0");
                else if (Math.rint(d) == d && Math.abs(d) < 1e15) sb.append(String.format(Locale.US, "%.2f", d));
                else sb.append(d);
            } else if (obj instanceof Number n) sb.append(n);
            else if (obj instanceof Map<?, ?> map) {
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
        if (parsed instanceof Map<?, ?> map) return (Map<String, Object>) map;
        return new LinkedHashMap<>();
    }

    private static long parsePriceToCents(Object raw) {
        if (raw == null) return 0L;
        if (raw instanceof Number n) return Math.round(n.doubleValue() * 100.0);
        if (raw instanceof Map<?, ?> map) {
            if (map.containsKey("value")) return parsePriceToCents(map.get("value"));
            if (map.containsKey("amount")) return parsePriceToCents(map.get("amount"));
            return 0L;
        }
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
            if (req.containsKey(dk) && req.get(dk) != null) return parsePriceToCents(req.get(dk));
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

    private static String asString(Object val, String fallback) { return val == null ? fallback : String.valueOf(val); }

    private static boolean isTruthy(String s) {
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "yes".equalsIgnoreCase(s);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return null;
    }

    private static String trimToNull(String s) { return isNonBlank(s) ? s.trim() : null; }
    private static String nullToEmpty(String s) { return s == null ? "" : s; }
    private static boolean isNonBlank(String s) { return s != null && !s.isBlank(); }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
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

    private static String readBody(InputStream is) throws IOException { return readStream(is); }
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
