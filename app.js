const GEMINI_KEY_STORAGE = "thriftscan_gemini_key";
const RECENT_SCANS_STORAGE = "thriftscan_recent_scans_v2";
const LOCAL_SALES_STORAGE = "thriftscan_local_sales_v1";
const GEMINI_PRIMARY_MODEL = "gemini-3.8-flash";
const GEMINI_FALLBACK_MODEL = "gemini-3.5-flash-lite";
let backendAvailable = false;
let soldCompsConfigured = false;
let ebayConfigured = false;
let dbMode = "offline";
let currentQuery = "Nike swoosh brown t-shirt";
let currentScanContext = { title: "", query: "", brand: "", category: "", eraTag: "", rnCode: "" };

const multiPhotos = {
  tag: null,
  front: null,
  back: null
};

let activeCamStream = null;
let activeCamTarget = null;
let currentCandidates = [];

function $(id) {
  return document.getElementById(id);
}

function setStatusBadge(text, isOnline) {
  const el = $("backendStatus");
  if (!el) return;
  el.textContent = text;
  el.classList.toggle("online", Boolean(isOnline));
}

function buildCompQuery(text, maxWords) {
  const limit = maxWords || 6;
  return String(text || "")
    .replace(/[^a-zA-Z0-9\s-]/g, " ")
    .replace(/\b(used|new|pre-owned|preowned|nwt|nwot|euc|guc|bnwt|mens|men|womens|women|unisex|adult|item|garment|clothing|apparel|authentic|genuine|rare|htf|with|and|the|for|from|size|sz|lot)\b/gi, " ")
    .replace(/\s+/g, " ")
    .trim()
    .split(" ")
    .filter(function (w, idx, arr) { return Boolean(w) && arr.indexOf(w) === idx; })
    .slice(0, limit)
    .join(" ");
}

function escapeHtml(str) {
  return String(str || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function renderCandidatePills(candidates, activeQuery) {
  const wrap = $("candidateQueriesWrap");
  const pillsEl = $("candidatePills");
  if (!wrap || !pillsEl) return;

  const cleanedList = (candidates || [])
    .map(function (c) {
      return {
        label: c.label || "Query",
        query: buildCompQuery(c.query || "", 7)
      };
    })
    .filter(function (c) { return Boolean(c.query); });

  currentCandidates = cleanedList;

  if (!cleanedList.length) {
    wrap.classList.add("hidden");
    pillsEl.innerHTML = "";
    return;
  }

  wrap.classList.remove("hidden");
  pillsEl.innerHTML = cleanedList.map(function (c, idx) {
    const isSelected = c.query.toLowerCase() === String(activeQuery || "").toLowerCase();
    return (
      '<button type="button" class="candidate-pill' + (isSelected ? " active" : "") + '" data-cand-idx="' + idx + '">' +
      escapeHtml(c.label + ": " + c.query) +
      "</button>"
    );
  }).join("");

  pillsEl.querySelectorAll("[data-cand-idx]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      const idx = parseInt(btn.getAttribute("data-cand-idx"), 10);
      const chosen = currentCandidates[idx];
      if (!chosen) return;
      const clean = updateCompLinks(chosen.query, { keepCandidates: true });
      renderCandidatePills(currentCandidates, clean);
      fetchSoldComps(clean, { brand: currentScanContext.brand, era: currentScanContext.eraTag, rn: currentScanContext.rnCode });
      fetchEbayBrowseItems(clean);
    });
  });
}

function renderDirectCompsFeed(cleanQuery, exactPlus, plus) {
  const listEl = $("directCompsList");
  const metaEl = $("compsFeedMeta");
  if (!listEl) return;

  const qPlus = plus || encodeURIComponent(cleanQuery).replace(/%20/g, "+");
  const qExact = exactPlus || encodeURIComponent('"' + cleanQuery + '"').replace(/%20/g, "+");

  const rows = [
    {
      label: "Sold & Completed (Recent First)",
      tag: "SOLD",
      href: "https://www.ebay.com/sch/i.html?_nkw=" + qPlus + "&LH_Sold=1&LH_Complete=1&_sop=13"
    },
    {
      label: "Exact Phrase Sold Comps",
      tag: "EXACT SOLD",
      href: "https://www.ebay.com/sch/i.html?_nkw=" + qExact + "&LH_Sold=1&LH_Complete=1&_sop=13"
    },
    {
      label: "Active Buy-It-Now (Lowest + Ship)",
      tag: "ACTIVE",
      href: "https://www.ebay.com/sch/i.html?_nkw=" + qPlus + "&LH_BIN=1&_sop=15"
    },
    {
      label: "Active Auctions (Ending Soonest)",
      tag: "AUCTION",
      href: "https://www.ebay.com/sch/i.html?_nkw=" + qPlus + "&LH_Auction=1&_sop=1"
    }
  ];

  let modeNote;
  if (!backendAvailable) {
    modeNote = '<div class="empty-history">Browser-Only Mode: start ThriftScanServer for multi-DB comps &amp; pricing. Direct marketplace links:</div>';
  } else if (!soldCompsConfigured && !ebayConfigured) {
    modeNote = '<div class="empty-history">Java DB Online, but no live API keys are set (SOLDCOMPS_API_KEY / EBAY_CLIENT_ID). Direct marketplace links:</div>';
  } else {
    const activeSources = [];
    if (soldCompsConfigured) activeSources.push("SoldComps");
    if (ebayConfigured) activeSources.push("eBay Browse");
    modeNote = '<div class="empty-history">Live APIs ready (' + activeSources.join(" + ") + '). Direct marketplace links:</div>';
  }

  listEl.innerHTML = modeNote + rows.map(function (r) {
    return (
      '<a class="comp-row-link" href="' + r.href + '" target="_blank" rel="noopener">' +
      "<span>" + r.label + "</span>" +
      "<small>" + r.tag + " →</small>" +
      "</a>"
    );
  }).join("");

  if (metaEl) {
    metaEl.textContent = 'Query: "' + cleanQuery + '"';
  }
}

function updateCompLinks(query, opts) {
  const clean = buildCompQuery(query, 6) || "Nike swoosh brown t-shirt";
  currentQuery = clean;
  if ($("searchQueryInput")) $("searchQueryInput").value = clean;

  const plus = encodeURIComponent(clean).replace(/%20/g, "+");
  const exactPlus = encodeURIComponent('"' + clean + '"').replace(/%20/g, "+");
  const encoded = encodeURIComponent(clean);

  if ($("linkEbaySold")) {
    $("linkEbaySold").href = "https://www.ebay.com/sch/i.html?_nkw=" + plus + "&LH_Sold=1&LH_Complete=1&_sop=13";
  }
  if ($("linkEbayExactSold")) {
    $("linkEbayExactSold").href = "https://www.ebay.com/sch/i.html?_nkw=" + exactPlus + "&LH_Sold=1&LH_Complete=1&_sop=13";
  }
  if ($("linkEbayActive")) {
    $("linkEbayActive").href = "https://www.ebay.com/sch/i.html?_nkw=" + plus + "&_sop=15";
  }
  if ($("linkPoshSold")) {
    $("linkPoshSold").href = "https://poshmark.com/search?query=" + encoded + "&availability=sold_out";
  }
  if ($("linkDepopSold")) {
    $("linkDepopSold").href = "https://www.google.com/search?q=" + encodeURIComponent('site:depop.com "Sold" ' + clean);
  }

  if (!opts || !opts.keepCandidates) {
    renderCandidatePills([], clean);
  }

  renderDirectCompsFeed(clean, exactPlus, plus);
  return clean;
}

function renderEvidenceReport(parsed) {
  const eraEl = $("evidenceEra");
  const codesEl = $("evidenceCodes");
  const badgeEl = $("confidenceBadge");
  const listEl = $("evidenceList");
  const tipEl = $("resellerTip");

  const era = parsed.estimatedEra || "Era: Needs tag/stitch check";
  const codes = parsed.tagOrStyleCodes || "Tag / RN / Style Code: None visible";
  const conf = Math.max(0, Math.min(100, parseInt(parsed.confidenceScore, 10) || 50));
  const points = Array.isArray(parsed.evidencePoints) && parsed.evidencePoints.length
    ? parsed.evidencePoints
    : ["Inspect neck tag font/color, care tag style code, and graphic placement to confirm exact release."];

  if (eraEl) eraEl.textContent = "Era: " + era;
  if (codesEl) codesEl.textContent = "Codes / Tag: " + codes;

  if (badgeEl) {
    badgeEl.textContent = "Confidence: " + conf + "%";
    badgeEl.className = "confidence-pill " + (conf >= 75 ? "high" : (conf >= 50 ? "med" : "low"));
  }

  if (listEl) {
    listEl.innerHTML = points.slice(0, 4).map(function (pt) {
      return "<li>" + escapeHtml(pt) + "</li>";
    }).join("");
  }

  if (tipEl && parsed.resellerTip) {
    tipEl.textContent = parsed.resellerTip;
  }
}

function calculateSellThroughRate() {
  const soldRaw = $("soldCountInput") ? $("soldCountInput").value.trim() : "";
  const activeRaw = $("activeCountInput") ? $("activeCountInput").value.trim() : "";
  const displayEl = $("strDisplay");
  const badgeEl = $("strBadge");
  if (!displayEl || !badgeEl) return;

  if (soldRaw === "" && activeRaw === "") {
    displayEl.textContent = "—";
    badgeEl.textContent = "Enter Sold & Active";
    badgeEl.className = "str-pill";
    return;
  }

  const sold = Math.max(0, parseInt(soldRaw || "0", 10) || 0);
  const active = Math.max(0, parseInt(activeRaw || "0", 10) || 0);
  const total = sold + active;

  if (total === 0) {
    displayEl.textContent = "0%";
    badgeEl.textContent = "No Comps";
    badgeEl.className = "str-pill";
    return;
  }

  const str = (sold / total) * 100;
  displayEl.textContent = str.toFixed(1) + "%";

  if (str >= 75) {
    badgeEl.textContent = "Fast Mover (" + sold + "/" + total + ")";
    badgeEl.className = "str-pill hot";
  } else if (str >= 40) {
    badgeEl.textContent = "Steady (" + sold + "/" + total + ")";
    badgeEl.className = "str-pill warm";
  } else {
    badgeEl.textContent = "Slow / Saturated (" + sold + "/" + total + ")";
    badgeEl.className = "str-pill slow";
  }
}

function parseSoldActiveFromText(rawText) {
  const text = String(rawText || "");
  const soldMatch = text.match(/(\d[\d,]*)\s*(?:\+\s*)?sold/i);
  const activeMatch = text.match(/(\d[\d,]*)\s*(?:\+\s*)?active/i);

  const soldVal = soldMatch ? parseInt(soldMatch[1].replace(/,/g, ""), 10) : null;
  const activeVal = activeMatch ? parseInt(activeMatch[1].replace(/,/g, ""), 10) : null;

  if (soldVal !== null && $("soldCountInput")) {
    $("soldCountInput").value = String(soldVal);
  }
  if (activeVal !== null && $("activeCountInput")) {
    $("activeCountInput").value = String(activeVal);
  }
  calculateSellThroughRate();
}

function getRecentScans() {
  try {
    const raw = localStorage.getItem(RECENT_SCANS_STORAGE);
    const list = raw ? JSON.parse(raw) : [];
    return Array.isArray(list) ? list : [];
  } catch (_) {
    return [];
  }
}

function renderRecentScans() {
  const listEl = $("recentScansList");
  if (!listEl) return;

  const scans = getRecentScans();
  if (!scans.length) {
    listEl.innerHTML = '<div class="empty-history">No scans saved yet. Run a scan or search to log items here.</div>';
    return;
  }

  listEl.innerHTML = scans.map(function (item, idx) {
    const priceText = typeof item.salePrice === "number" && item.salePrice > 0
      ? "$" + item.salePrice.toFixed(0)
      : "";
    return (
      '<div class="recent-item">' +
      '<div class="recent-info">' +
      "<strong>" + escapeHtml(item.title || item.query) + "</strong>" +
      "<small>" + escapeHtml(item.query) + (item.timeLabel ? " • " + escapeHtml(item.timeLabel) : "") + "</small>" +
      "</div>" +
      '<div class="recent-actions">' +
      (priceText ? '<span class="recent-price">' + priceText + "</span>" : "") +
      '<button type="button" class="recent-load-btn" data-scan-idx="' + idx + '">Load</button>' +
      "</div>" +
      "</div>"
    );
  }).join("");

  listEl.querySelectorAll("[data-scan-idx]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      const idx = parseInt(btn.getAttribute("data-scan-idx"), 10);
      const entry = getRecentScans()[idx];
      if (!entry) return;

      const clean = updateCompLinks(entry.query);
      currentScanContext = {
        title: entry.title || clean,
        query: clean,
        brand: extractBrandFromText(entry.title || clean),
        eraTag: extractEraFromText((entry.report && entry.report.estimatedEra) || ""),
        rnCode: extractRnFromText((entry.report && entry.report.tagOrStyleCodes) || "")
      };
      if ($("itemTitleLabel")) $("itemTitleLabel").textContent = entry.title || clean;
      if (entry.report) renderEvidenceReport(entry.report);
      if (typeof entry.salePrice === "number" && entry.salePrice > 0 && $("salePriceInput")) {
        $("salePriceInput").value = entry.salePrice.toFixed(2);
        calculateProfitAndMaxBuy();
      }
      fetchSoldComps(clean, {
        brand: currentScanContext.brand,
        era: currentScanContext.eraTag,
        rn: currentScanContext.rnCode,
        fallbackSuggested: entry.salePrice || 0
      });
      fetchEbayBrowseItems(clean);
      window.scrollTo({ top: 0, behavior: "smooth" });
    });
  });
}

function saveRecentScan(entry) {
  const scans = getRecentScans();
  const normalizedQuery = buildCompQuery(entry.query || entry.title, 7);
  if (!normalizedQuery) return;

  const filtered = scans.filter(function (s) {
    return (s.query || "").toLowerCase() !== normalizedQuery.toLowerCase();
  });

  const now = new Date();
  const timeLabel = now.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });

  filtered.unshift({
    title: entry.title || normalizedQuery,
    query: normalizedQuery,
    salePrice: typeof entry.salePrice === "number" ? entry.salePrice : 0,
    report: entry.report || null,
    timeLabel: timeLabel
  });

  localStorage.setItem(RECENT_SCANS_STORAGE, JSON.stringify(filtered.slice(0, 12)));
  renderRecentScans();
}

function clearRecentScans() {
  localStorage.removeItem(RECENT_SCANS_STORAGE);
  renderRecentScans();
}

function extractRnFromText(text) {
  const m = String(text || "").match(/\bRN\s*#?\s*(\d{4,7})\b/i);
  return m ? ("RN" + m[1]) : "";
}

function extractEraFromText(text) {
  const m = String(text || "").match(/\b(70s|80s|90s|Y2K|2000s|00s|199\d|198\d|201\d|Modern)\b/i);
  return m ? m[1].toUpperCase() : "";
}

function extractBrandFromText(text) {
  const known = [
    "Nike", "Adidas", "Carhartt", "Patagonia", "The North Face", "Ralph Lauren",
    "Levi's", "Champion", "Stussy", "Supreme", "Harley-Davidson", "Dickies",
    "Wrangler", "Russell Athletic", "Starter", "Reebok", "Jordan", "Arc'teryx",
    "Lululemon", "Columbia", "Eddie Bauer", "L.L.Bean", "Pendleton", "Gap",
    "Under Armour", "New Balance"
  ];
  const lower = String(text || "").toLowerCase();
  for (let i = 0; i < known.length; i++) {
    if (lower.indexOf(known[i].toLowerCase()) >= 0) return known[i];
  }
  return "";
}

function getLocalSales() {
  try {
    const raw = localStorage.getItem(LOCAL_SALES_STORAGE);
    const list = raw ? JSON.parse(raw) : [];
    return Array.isArray(list) ? list : [];
  } catch (_) {
    return [];
  }
}

function saveLocalSale(saleObj) {
  const list = getLocalSales();
  list.unshift(saleObj);
  localStorage.setItem(LOCAL_SALES_STORAGE, JSON.stringify(list.slice(0, 200)));
}

function updateDbStatsPill(totalComps, totalSales, mode, topBrands) {
  const pill = $("dbStatsPill");
  if (!pill) return;
  if (!backendAvailable) {
    const localCount = getLocalSales().length;
    pill.textContent = "DB: offline" + (localCount ? " • " + localCount + " local" : "");
    pill.title = "Browser-Only Mode (Java backend offline)";
    return;
  }
  pill.textContent = "DB: " + totalComps + " comps • " + totalSales + " sales";
  const brandText = Array.isArray(topBrands) && topBrands.length
    ? " | Top: " + topBrands.slice(0, 3).map(function (b) { return b.brand + " (" + b.count + ")"; }).join(", ")
    : "";
  pill.title = "Store: " + String(mode || "jsonl").toUpperCase() + brandText;
}

async function fetchDbStats() {
  if (!backendAvailable) {
    updateDbStatsPill(0, 0, "offline", []);
    return;
  }
  try {
    const res = await fetch("/api/db/stats");
    if (!res.ok) return;
    const data = await res.json();
    dbMode = data.dbMode || dbMode;
    updateDbStatsPill(data.totalComps || 0, data.totalSales || 0, dbMode, data.topBrands || []);
  } catch (_) {
    updateDbStatsPill(0, 0, "offline", []);
  }
}

function setCompSourceBadge(text, variant) {
  const badge = $("compSourceBadge");
  if (!badge) return;
  badge.textContent = text;
  badge.className = "comp-source-badge" + (variant ? " " + variant : "");
}

function setTargetPriceSourceBadge(text, variant) {
  const badge = $("targetPriceSourceBadge");
  if (!badge) return;
  badge.textContent = text;
  badge.className = "comp-source-badge subtle" + (variant ? " " + variant : "");
}

function formatMoney(num) {
  const n = Number(num);
  return isFinite(n) ? "$" + n.toFixed(2) : "—";
}

function getSelectedCondition() {
  return ($("conditionSelect") && $("conditionSelect").value) || "good";
}

function renderSoldCompsPanel(data, fallbackSuggested) {
  const statsBox = $("compsStatsBox");
  const listEl = $("cachedCompsList");
  const warningEl = $("compsWarningNote");
  const breakdownEl = $("platformBreakdownRow");
  const diagEl = $("sourcesDiagnosticsRow");
  const estPriceEl = $("estResalePrice");
  const estConfEl = $("estPriceConfidenceBadge");
  const estNoteEl = $("estPriceNote");

  if (!data) {
    setCompSourceBadge("Browser-Only Mode", "offline");
    if (statsBox) statsBox.classList.add("hidden");
    if (listEl) listEl.classList.add("hidden");
    if (fallbackSuggested > 0) {
      setTargetPriceSourceBadge("Target Price: AI Estimate", "");
    }
    return;
  }

  const sampleSize = Number(data.sampleSize) || 0;
  const soldCount = Number(data.soldCount) || 0;
  const activeCount = Number(data.activeCount) || 0;
  const rawCount = Number(data.rawCount) || 0;
  const freshCount = Number(data.freshCompsCount) || 0;
  const mySalesCount = Number(data.mySalesCount) || 0;
  const mySalesMedian = Number(data.mySalesMedian) || 0;
  const medianSold = Number(data.medianSoldPrice) || 0;
  const estResale = Number(data.estimatedResalePrice || data.recommendedPrice) || 0;
  const activeMedian = Number(data.activeMedianPrice) || 0;
  const p25 = Number(data.p25Price) || 0;
  const p75 = Number(data.p75Price) || 0;
  const avgSold = Number(data.averageSoldPrice) || 0;
  const outliersRemoved = Number(data.outliersRemoved) || 0;
  const confScore = Number(data.confidenceScore) || 0;
  const confLabel = data.confidenceLabel || "Low";

  if (mySalesCount >= 3 && mySalesMedian > 0) {
    setCompSourceBadge("Your Past Sales (" + mySalesCount + ")", "personal");
  } else if (data.usedLiveApi && (data.newSavedCount || 0) > 0) {
    setCompSourceBadge("Live Multi-DB + Saved (" + freshCount + ")", "live");
  } else if (soldCount > 0) {
    setCompSourceBadge("Local DB Cache (" + soldCount + " sold" + (activeCount ? ", " + activeCount + " act" : "") + ")", "cache");
  } else if (activeCount > 0) {
    setCompSourceBadge("Active Market Est. (" + activeCount + " active)", "cache");
  } else if (data.soldCompsConfigured || data.ebayConfigured) {
    setCompSourceBadge("0 Comps Matched", "");
  } else {
    setCompSourceBadge("No API Keys — Local DB Only", "offline");
  }

  if (statsBox) {
    statsBox.classList.remove("hidden");
    if (estPriceEl) {
      estPriceEl.textContent = estResale > 0 ? formatMoney(estResale) : (fallbackSuggested > 0 ? ("~" + formatMoney(fallbackSuggested)) : "—");
    }
    if (estConfEl) {
      estConfEl.textContent = estResale > 0 ? (confLabel + " • " + confScore + "%") : "No comps";
      estConfEl.className = "confidence-pill " + (confScore >= 75 ? "high" : (confScore >= 45 ? "med" : "low"));
    }
    if (estNoteEl) {
      const notes = Array.isArray(data.valuationNotes) ? data.valuationNotes.slice() : [];
      if (Array.isArray(data.queriesTried) && data.queriesTried.length > 1) {
        notes.push("Tried: " + data.queriesTried.join(" → "));
      }
      estNoteEl.textContent = notes.join(" • ");
    }

    if ($("statMedianSold")) {
      $("statMedianSold").textContent = sampleSize > 0
        ? formatMoney(medianSold)
        : (activeMedian > 0 ? (formatMoney(activeMedian) + " ask") : "—");
    }
    if ($("statP25P75")) {
      $("statP25P75").textContent = (p25 > 0 || p75 > 0)
        ? ("$" + p25.toFixed(0) + "–$" + p75.toFixed(0))
        : "—";
    }
    if ($("statAvgSold")) {
      $("statAvgSold").textContent = sampleSize > 0 ? formatMoney(avgSold) : "—";
    }
    if ($("statSampleSize")) {
      const sampleTxt = soldCount > 0
        ? (sampleSize + " sold" + (outliersRemoved > 0 ? " (-" + outliersRemoved + ")" : ""))
        : (activeCount > 0 ? (activeCount + " active") : ("0/" + rawCount));
      $("statSampleSize").textContent = sampleTxt;
    }
  }

  if (breakdownEl) {
    const pills = [];
    if (mySalesCount > 0) {
      pills.push('<span class="platform-pill mine">Your Sales: ' + mySalesCount + " • med " + formatMoney(mySalesMedian) + "</span>");
    }
    const pb = data.platformBreakdown || {};
    Object.keys(pb).forEach(function (plat) {
      const info = pb[plat];
      if (!info) return;
      const tag = info.type === "active" ? " ask" : " sold";
      pills.push('<span class="platform-pill">' + escapeHtml(plat) + ": " + info.count + tag + " • " + formatMoney(info.median) + "</span>");
    });
    breakdownEl.innerHTML = pills.join("");
  }

  if (diagEl) {
    const sources = Array.isArray(data.sourcesChecked) ? data.sourcesChecked : [];
    diagEl.innerHTML = sources.map(function (s) {
      const st = String(s.status || "empty");
      const text = s.name + ": " + (st === "unconfigured" ? "no key" : (st === "error" ? "err" : s.count));
      return '<span class="diag-pill ' + escapeHtml(st) + '" title="' + escapeHtml(s.detail || "") + '">' + escapeHtml(text) + "</span>";
    }).join("");
  }

  if (warningEl) {
    if (data.warning) {
      warningEl.textContent = data.warning;
      warningEl.classList.remove("hidden");
    } else {
      warningEl.classList.add("hidden");
      warningEl.textContent = "";
    }
  }

  // Auto-populate Target Sale ($) using blended condition-adjusted estimate
  const saleInput = $("salePriceInput");
  if (saleInput) {
    if (estResale > 0) {
      saleInput.value = estResale.toFixed(2);
      const srcMap = {
        my_sales: ["Target: Your Past Sales (" + mySalesCount + ")", "personal"],
        sold_iqr: ["Target: Sold IQR (" + sampleSize + ", " + (data.conditionLabel || "Good") + ")", data.usedLiveApi ? "live" : "cache"],
        blended_sold_active: ["Target: Blended Sold+Active (" + confLabel + ")", "live"],
        sold_thin: ["Target: Thin Sold (" + sampleSize + " comp)", "cache"],
        active_estimate: ["Target: Active Est. ×0.80 (" + activeCount + ")", "cache"]
      };
      const badgePair = srcMap[data.priceSource] || ["Target: Multi-DB Estimate", "cache"];
      setTargetPriceSourceBadge(badgePair[0], badgePair[1]);
      calculateProfitAndMaxBuy();
    } else if (fallbackSuggested && fallbackSuggested > 0) {
      saleInput.value = Number(fallbackSuggested).toFixed(2);
      setTargetPriceSourceBadge("Target: AI Estimate (0 comps)", "");
      calculateProfitAndMaxBuy();
    }
  }

  if (listEl) {
    const items = Array.isArray(data.items) ? data.items.slice(0, 15) : [];
    if (!items.length) {
      listEl.classList.remove("hidden");
      listEl.innerHTML = '<div class="empty-history">No matching comps yet. Try a shorter query (e.g. brand + item type), click <b>⚡ Scour All DBs</b>, or check your API key badges above.</div>';
    } else {
      listEl.classList.remove("hidden");
      listEl.innerHTML = items.map(function (it) {
        const href = it.url || "#";
        const ship = Number(it.shippingPrice) || 0;
        const pType = String(it.priceType || "sold").toLowerCase();
        const tagClass = pType === "active" ? "active" : (pType === "best_offer" ? "bo" : "sold");
        const tagText = pType === "active" ? "ACTIVE" : (pType === "best_offer" ? "BO" : "SOLD");
        const metaParts = [String(it.platform || "ebay").toUpperCase()];
        if (it.relevanceScore) metaParts.push(it.relevanceScore + "% match");
        if (it.conditionLabel) metaParts.push(it.conditionLabel);
        if (it.soldAt && pType !== "active") metaParts.push(it.soldAt);

        const rawTotal = Number(it.totalPrice) || (Number(it.soldPrice) + ship);
        const adj = Number(it.adjustedPrice) || rawTotal;
        const showAdj = Math.abs(adj - rawTotal) >= 1.5;

        return (
          '<a class="cached-comp-row" href="' + escapeHtml(href) + '" target="_blank" rel="noopener">' +
          '<div class="cached-comp-main">' +
          '<span class="cached-comp-title"><span class="comp-type-tag ' + tagClass + '">' + tagText + "</span>" + escapeHtml(it.title || data.query) + "</span>" +
          '<span class="cached-comp-meta">' + escapeHtml(metaParts.join(" • ")) + "</span>" +
          "</div>" +
          '<div class="cached-comp-price">' +
          "<strong>" + formatMoney(it.soldPrice) + "</strong>" +
          "<small>" + (ship > 0 ? "+" + formatMoney(ship) + " ship" : "free ship") + (showAdj ? " → " + formatMoney(adj) : "") + "</small>" +
          "</div>" +
          "</a>"
        );
      }).join("");
    }
  }
}

async function fetchSoldComps(query, opts) {
  const options = opts || {};
  const cleanQ = buildCompQuery(query || currentQuery, 6);
  if (!cleanQ) return;

  if (!backendAvailable) {
    renderSoldCompsPanel(null, options.fallbackSuggested || 0);
    return;
  }

  const refreshBtn = $("refreshLiveCompsBtn");
  const scourBtn = $("scourAllBtn");
  if (refreshBtn) {
    refreshBtn.disabled = true;
    refreshBtn.textContent = options.refresh ? "Loading..." : "Checking...";
  }
  if (scourBtn) {
    scourBtn.disabled = true;
    if (options.scour) scourBtn.textContent = "Scouring...";
  }
  setCompSourceBadge(options.scour ? "Scouring eBay + Posh + Mercari..." : (options.refresh ? "Refreshing live comps..." : "Checking Local DB..."), "cache");

  try {
    const params = new URLSearchParams({ q: cleanQ, condition: options.condition || getSelectedCondition() });
    if (options.refresh) params.set("refresh", "1");
    if (options.scour) params.set("scour", "1");
    if (options.brand) params.set("brand", options.brand);
    if (options.category) params.set("category", options.category);
    if (options.era) params.set("era", options.era);
    if (options.rn) params.set("rn", options.rn);

    const res = await fetch("/api/comps/all?" + params.toString());
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));
    renderSoldCompsPanel(data, options.fallbackSuggested || 0);
    fetchDbStats();
  } catch (err) {
    setCompSourceBadge("Comp fetch error", "offline");
    if ($("compsWarningNote")) {
      $("compsWarningNote").textContent = "Could not load comps: " + err.message;
      $("compsWarningNote").classList.remove("hidden");
    }
    if ($("compsStatsBox")) $("compsStatsBox").classList.remove("hidden");
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = !backendAvailable;
      refreshBtn.textContent = "↻ Refresh";
    }
    if (scourBtn) {
      scourBtn.disabled = !backendAvailable;
      scourBtn.textContent = "⚡ Scour All DBs";
    }
  }
}

function renderMySales(sales, totals) {
  const summaryEl = $("mySalesSummary");
  const listEl = $("mySalesList");
  if (!listEl) return;

  const rows = Array.isArray(sales) ? sales : [];
  if (summaryEl) {
    if (!rows.length) {
      summaryEl.textContent = "0 sales logged yet.";
    } else {
      const rev = totals && typeof totals.revenue === "number" ? totals.revenue : 0;
      const net = totals && typeof totals.netProfit === "number" ? totals.netProfit : 0;
      const avgDays = totals && totals.avgDaysToSell !== null && totals.avgDaysToSell !== undefined
        ? totals.avgDaysToSell + "d avg"
        : "—";
      summaryEl.textContent = rows.length + " sales • Rev " + formatMoney(rev)
        + " • Net " + (net >= 0 ? "+" : "") + formatMoney(net) + " • " + avgDays;
    }
  }

  if (!rows.length) {
    listEl.innerHTML = '<div class="empty-history">No personal sales logged yet. Use "+ Log Actual Sale" in Section 3.</div>';
    return;
  }

  listEl.innerHTML = rows.slice(0, 25).map(function (s) {
    const net = Number(s.netProfit) || 0;
    const netClass = net >= 0 ? "pos" : "neg";
    const metaParts = [String(s.platform || "ebay").toUpperCase()];
    if (s.soldAt) metaParts.push(s.soldAt);
    if (s.daysToSell !== null && s.daysToSell !== undefined) metaParts.push(s.daysToSell + "d");
    metaParts.push("Sold " + formatMoney(s.grossSale));
    return (
      '<div class="recent-item">' +
      '<div class="recent-info">' +
      "<strong>" + escapeHtml(s.title || "Item") + "</strong>" +
      "<small>" + escapeHtml(metaParts.join(" • ")) + "</small>" +
      "</div>" +
      '<div class="recent-actions">' +
      '<span class="recent-price sale-profit ' + netClass + '">' + (net >= 0 ? "+" : "-") + "$" + Math.abs(net).toFixed(2) + "</span>" +
      "</div>" +
      "</div>"
    );
  }).join("");
}

async function fetchMySales() {
  if (!backendAvailable) {
    const localSales = getLocalSales();
    let rev = 0;
    let net = 0;
    let dSum = 0;
    let dCnt = 0;
    localSales.forEach(function (s) {
      rev += Number(s.grossSale) || 0;
      net += Number(s.netProfit) || 0;
      if (s.daysToSell !== null && s.daysToSell !== undefined && s.daysToSell !== "") {
        dSum += Number(s.daysToSell) || 0;
        dCnt++;
      }
    });
    renderMySales(localSales, {
      revenue: rev,
      netProfit: net,
      avgDaysToSell: dCnt > 0 ? Math.round((dSum / dCnt) * 10) / 10 : null
    });
    return;
  }

  try {
    const res = await fetch("/api/sales?limit=50");
    if (!res.ok) return;
    const data = await res.json();
    renderMySales(data.sales || [], data.totals || null);
  } catch (_) {
    // Ignore transient errors
  }
}

function updateLogSaleNetPreview() {
  const el = $("logSaleNetPreview");
  if (!el) return;
  const buy = parseFloat($("logBuyCostInput") && $("logBuyCostInput").value) || 0;
  const sold = parseFloat($("logSoldPriceInput") && $("logSoldPriceInput").value) || 0;
  const fees = parseFloat($("logFeesInput") && $("logFeesInput").value) || 0;
  const ship = parseFloat($("logShippingInput") && $("logShippingInput").value) || 0;
  if (sold <= 0) {
    el.textContent = "Net Profit: —";
    el.className = "log-net-preview";
    return;
  }
  const net = sold - fees - buy - ship;
  el.textContent = "Net Profit: " + (net >= 0 ? "+$" : "-$") + Math.abs(net).toFixed(2);
  el.className = "log-net-preview " + (net >= 0 ? "pos" : "neg");
}

function toggleLogSaleDrawer(forceOpen) {
  const drawer = $("logSaleDrawer");
  if (!drawer) return;
  const shouldOpen = typeof forceOpen === "boolean" ? forceOpen : drawer.classList.contains("hidden");
  drawer.classList.toggle("hidden", !shouldOpen);
  if (shouldOpen) {
    const buyVal = parseFloat($("buyCostInput") && $("buyCostInput").value) || 0;
    const saleVal = parseFloat($("salePriceInput") && $("salePriceInput").value) || 0;
    const shipVal = parseFloat($("shippingInput") && $("shippingInput").value) || 0;
    if ($("logBuyCostInput") && !$("logBuyCostInput").value) $("logBuyCostInput").value = buyVal.toFixed(2);
    if ($("logSoldPriceInput") && !$("logSoldPriceInput").value) $("logSoldPriceInput").value = saleVal.toFixed(2);
    if ($("logShippingInput") && !$("logShippingInput").value) $("logShippingInput").value = shipVal.toFixed(2);
    if ($("logFeesInput") && !$("logFeesInput").value && saleVal > 0) {
      const estFees = (saleVal * 0.136) + (saleVal > 10 ? 0.40 : 0.30);
      $("logFeesInput").value = estFees.toFixed(2);
    }
    if ($("logSaleStatus")) $("logSaleStatus").classList.add("hidden");
    updateLogSaleNetPreview();
  }
}

async function submitActualSale() {
  const statusEl = $("logSaleStatus");
  const platform = $("salePlatformInput") ? $("salePlatformInput").value : "ebay";
  const buyCost = parseFloat($("logBuyCostInput") && $("logBuyCostInput").value) || 0;
  const grossSale = parseFloat($("logSoldPriceInput") && $("logSoldPriceInput").value) || 0;
  const platformFees = parseFloat($("logFeesInput") && $("logFeesInput").value) || 0;
  const shippingCost = parseFloat($("logShippingInput") && $("logShippingInput").value) || 0;
  const daysRaw = $("logDaysInput") ? $("logDaysInput").value.trim() : "";
  const daysToSell = daysRaw === "" ? null : Math.max(0, parseInt(daysRaw, 10) || 0);
  const netProfit = grossSale - platformFees - buyCost - shippingCost;

  if (grossSale <= 0) {
    if (statusEl) {
      statusEl.textContent = "Enter a Sold Price greater than $0.";
      statusEl.className = "log-sale-status err";
      statusEl.classList.remove("hidden");
    }
    return;
  }

  const title = ($("itemTitleLabel") && $("itemTitleLabel").textContent.trim()) || currentQuery || "Logged Sale";
  const payload = {
    platform: platform,
    title: title,
    brand: currentScanContext.brand || extractBrandFromText(title),
    eraTag: currentScanContext.eraTag || extractEraFromText(title),
    buyCost: buyCost,
    grossSale: grossSale,
    platformFees: platformFees,
    shippingCost: shippingCost,
    netProfit: Math.round(netProfit * 100) / 100,
    daysToSell: daysToSell,
    soldAt: new Date().toISOString().slice(0, 10)
  };

  if (!backendAvailable) {
    saveLocalSale(payload);
    if (statusEl) {
      statusEl.textContent = "Saved locally in browser (Java backend offline).";
      statusEl.className = "log-sale-status";
      statusEl.classList.remove("hidden");
    }
    updateDbStatsPill(0, 0, "offline", []);
    fetchMySales();
    return;
  }

  try {
    const res = await fetch("/api/sales", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload)
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));
    if (statusEl) {
      statusEl.textContent = "Saved! Net " + (netProfit >= 0 ? "+$" : "-$") + Math.abs(netProfit).toFixed(2)
        + " logged to " + (data.dbMode || dbMode).toUpperCase() + " ledger.";
      statusEl.className = "log-sale-status";
      statusEl.classList.remove("hidden");
    }
    if (data.stats) {
      updateDbStatsPill(data.stats.totalComps || 0, data.stats.totalSales || 0, data.stats.dbMode || dbMode, data.stats.topBrands || []);
    } else {
      fetchDbStats();
    }
    fetchMySales();
  } catch (err) {
    if (statusEl) {
      statusEl.textContent = "Error saving sale: " + err.message;
      statusEl.className = "log-sale-status err";
      statusEl.classList.remove("hidden");
    }
  }
}

async function checkJavaBackend() {
  const refreshBtn = $("refreshLiveCompsBtn");
  const scourBtn = $("scourAllBtn");
  if (window.location.protocol === "file:") {
    backendAvailable = false;
    soldCompsConfigured = false;
    ebayConfigured = false;
    dbMode = "offline";
    setStatusBadge("Browser-Only Mode", false);
    if (refreshBtn) refreshBtn.disabled = true;
    if (scourBtn) scourBtn.disabled = true;
    renderDirectCompsFeed(currentQuery);
    renderSoldCompsPanel(null, 0);
    updateDbStatsPill(0, 0, "offline", []);
    fetchMySales();
    return;
  }

  try {
    const res = await fetch("/api/health");
    if (!res.ok) throw new Error("Offline");
    const data = await res.json();
    backendAvailable = true;
    soldCompsConfigured = Boolean(data.soldCompsConfigured);
    ebayConfigured = Boolean(data.ebayConfigured);
    dbMode = data.dbMode || "jsonl";
    if (refreshBtn) refreshBtn.disabled = false;
    if (scourBtn) scourBtn.disabled = false;

    const parts = [];
    if (ebayConfigured) parts.push("eBay");
    if (soldCompsConfigured) parts.push("SoldComps");
    const label = parts.length
      ? ("Java + " + parts.join("/") + " (" + dbMode.toUpperCase() + ")")
      : ("Java Online — No API Keys (" + dbMode.toUpperCase() + ")");
    setStatusBadge(label, true);

    renderDirectCompsFeed(currentQuery);
    fetchDbStats();
    fetchMySales();
    fetchSoldComps(currentQuery, {
      brand: currentScanContext.brand,
      category: currentScanContext.category,
      era: currentScanContext.eraTag,
      rn: currentScanContext.rnCode
    });
  } catch (_) {
    backendAvailable = false;
    soldCompsConfigured = false;
    ebayConfigured = false;
    dbMode = "offline";
    if (refreshBtn) refreshBtn.disabled = true;
    if (scourBtn) scourBtn.disabled = true;
    setStatusBadge("Browser-Only Mode", false);
    renderDirectCompsFeed(currentQuery);
    renderSoldCompsPanel(null, 0);
    updateDbStatsPill(0, 0, "offline", []);
    fetchMySales();
  }
}

async function calculateProfitAndMaxBuy() {
  const buyCost = parseFloat($("buyCostInput") && $("buyCostInput").value) || 0;
  const salePrice = parseFloat($("salePriceInput") && $("salePriceInput").value) || 0;
  const shippingCost = parseFloat($("shippingInput") && $("shippingInput").value) || 0;
  const targetProfit = parseFloat($("targetProfitInput") && $("targetProfitInput").value) || 25;
  const feeRate = 0.136;

  let netProfit;
  let maxBuyPrice;
  let roiPct;

  if (backendAvailable) {
    try {
      const res = await fetch("/api/calc", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ buyCost, salePrice, shippingCost, feeRate, targetProfit })
      });
      if (res.ok) {
        const data = await res.json();
        netProfit = data.netProfit;
        maxBuyPrice = data.maxBuyPrice;
        roiPct = data.roiPct;
        if ($("calcSourceBadge")) $("calcSourceBadge").textContent = "Java /api/calc";
      }
    } catch (_) {
      backendAvailable = false;
    }
  }

  if (typeof netProfit !== "number") {
    const fixedFee = salePrice > 10 ? 0.40 : (salePrice > 0 ? 0.30 : 0);
    const fees = salePrice > 0 ? (salePrice * feeRate) + fixedFee : 0;
    netProfit = salePrice - fees - buyCost - shippingCost;
    maxBuyPrice = Math.max(0, salePrice - fees - shippingCost - targetProfit);
    roiPct = buyCost > 0 ? (netProfit / buyCost) * 100 : 0;
    if ($("calcSourceBadge")) $("calcSourceBadge").textContent = "JS Local Calc";
  }

  const netEl = $("netProfitDisplay");
  if (netEl) {
    netEl.textContent = (netProfit >= 0 ? "+$" : "-$") + Math.abs(netProfit).toFixed(2);
    netEl.className = netProfit >= 0 ? "pos" : "neg";
  }
  if ($("maxBuyDisplay")) $("maxBuyDisplay").textContent = "$" + maxBuyPrice.toFixed(2);
  if ($("roiDisplay")) $("roiDisplay").textContent = buyCost > 0 ? Math.round(roiPct) + "%" : "N/A";
}

function setEbayActiveStatus(text, variant) {
  const el = $("ebayActiveStatus");
  if (!el) return;
  if (!text) {
    el.classList.add("hidden");
    el.textContent = "";
    return;
  }
  el.textContent = text;
  el.className = "ebay-active-status" + (variant ? " " + variant : "");
}

function renderEbayApiItems(data, fallbackQuery) {
  if (!$("ebayApiResults")) return;
  if (!data || !Array.isArray(data.itemSummaries) || !data.itemSummaries.length) {
    $("ebayApiResults").classList.add("hidden");
    return;
  }

  if (typeof data.total === "number" && $("activeCountInput")) {
    $("activeCountInput").value = String(data.total);
    calculateSellThroughRate();
  }

  const usedQ = data.queryUsed || fallbackQuery;
  setEbayActiveStatus(
    "eBay Active Browse API: " + data.itemSummaries.length + " shown"
      + (typeof data.total === "number" ? " (" + data.total + " total)" : "")
      + ' via "' + usedQ + '"',
    "ok"
  );

  const items = data.itemSummaries.slice(0, 6);
  $("ebayApiResults").innerHTML = items.map(function (it) {
    const price = it.price && it.price.value ? "$" + Number(it.price.value).toFixed(2) : "N/A";
    const cond = it.condition ? " • " + it.condition : "";
    const url = it.itemWebUrl || "#";
    return (
      '<a class="api-item" href="' + escapeHtml(url) + '" target="_blank" rel="noopener" style="text-decoration:none;color:inherit;">' +
      "<span>" + escapeHtml((it.title || fallbackQuery) + cond) + "</span>" +
      "<strong>" + price + "</strong>" +
      "</a>"
    );
  }).join("");
  $("ebayApiResults").classList.remove("hidden");
}

async function fetchEbayBrowseItems(query) {
  if (!backendAvailable) {
    setEbayActiveStatus("", "");
    return;
  }
  if (!ebayConfigured) {
    setEbayActiveStatus("eBay Browse API not configured — set EBAY_CLIENT_ID & EBAY_CLIENT_SECRET for live active listings.", "warn");
    renderEbayApiItems(null, query);
    return;
  }
  try {
    const params = new URLSearchParams({ q: query });
    if (currentScanContext.brand) params.set("brand", currentScanContext.brand);
    if (currentScanContext.category) params.set("category", currentScanContext.category);
    const res = await fetch("/api/ebay/search?" + params.toString());
    const data = await res.json();
    if (!res.ok) {
      setEbayActiveStatus("eBay Browse API error: " + (data.error || ("HTTP " + res.status)), "err");
      renderEbayApiItems(null, query);
      return;
    }
    if (!Array.isArray(data.itemSummaries) || !data.itemSummaries.length) {
      const tried = Array.isArray(data.queriesTried) ? data.queriesTried.join(" → ") : query;
      setEbayActiveStatus('eBay Browse API returned 0 active listings (tried: ' + tried + ").", "warn");
      renderEbayApiItems(null, query);
      return;
    }
    renderEbayApiItems(data, query);
  } catch (err) {
    setEbayActiveStatus("eBay Browse API error: " + err.message, "err");
    renderEbayApiItems(null, query);
  }
}

async function fetchEbayVisualMatches(base64Jpeg, queryHint) {
  if (!backendAvailable || !base64Jpeg) return;
  try {
    const res = await fetch("/api/ebay/search-by-image", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ imageBase64: base64Jpeg })
    });
    const data = await res.json();
    if (!res.ok) return;
    renderEbayApiItems(data, queryHint);
  } catch (_) {
    // Ignore visual API errors when unconfigured
  }
}

function compressDataUrl(dataUrl, maxDim, quality) {
  const limit = maxDim || 1400;
  const q = quality || 0.88;
  return new Promise(function (resolve, reject) {
    const img = new Image();
    img.onload = function () {
      let w = img.width;
      let h = img.height;
      if (w > limit || h > limit) {
        if (w > h) {
          h = Math.round((h * limit) / w);
          w = limit;
        } else {
          w = Math.round((w * limit) / h);
          h = limit;
        }
      }
      const canvas = document.createElement("canvas");
      canvas.width = w;
      canvas.height = h;
      canvas.getContext("2d").drawImage(img, 0, 0, w, h);
      const outUrl = canvas.toDataURL("image/jpeg", q);
      resolve({
        dataUrl: outUrl,
        base64: outUrl.split(",")[1],
        mimeType: "image/jpeg"
      });
    };
    img.onerror = reject;
    img.src = dataUrl;
  });
}

function compressImageFile(file, maxDim, quality) {
  return new Promise(function (resolve, reject) {
    const reader = new FileReader();
    reader.onload = function (e) {
      compressDataUrl(e.target.result, maxDim, quality).then(resolve).catch(reject);
    };
    reader.onerror = reject;
    reader.readAsDataURL(file);
  });
}

function buildEvidencePrompt(multiMode) {
  const intro = multiMode
    ? "You are a vintage & secondhand garment authenticator like Bidstitch. Analyze all attached photos together (Tag/RN#, Front, and/or Back)."
    : "You are a vintage & secondhand garment authenticator like Bidstitch. Analyze this photo and state only concrete physical evidence.";

  return [
    intro,
    "Do NOT invent tag text, RN numbers, or style codes that are not visible.",
    "Lower confidenceScore whenever a neck tag or care/style tag is missing or blurry.",
    "Build 3 HIGH-RECALL eBay search queries that REAL sellers write in titles (ALWAYS include the brand AND item type noun like t-shirt, hoodie, jacket, jeans, sneakers):",
    "1) Primary (3-5 words): Brand + model/graphic + item type (e.g. 'Carhartt Detroit jacket' or 'Nike swoosh brown t-shirt'). Avoid overly obscure adjectives like 'arched block' or 'slightly faded'.",
    "2) Tag/Era (4-6 words): Brand + style code/RN or era + item type (only if visible, else brand + color + item type).",
    "3) Broad (2-3 words): Brand + item type (guaranteed to return comps).",
    "Estimate visible condition as one of: new, like_new, good, fair, poor.",
    "Return ONLY valid JSON with keys:",
    '{"itemName":"Specific title","brand":"Nike","category":"T-Shirt","estimatedCondition":"good","estimatedEra":"e.g. Modern / Y2K / 90s","tagOrStyleCodes":"Visible codes or None visible","confidenceScore":65,"evidencePoints":["Physical observation 1","Physical observation 2"],"candidateQueries":[{"label":"Best","query":"..."},{"label":"Era/Code","query":"..."},{"label":"Broad","query":"..."}],"ebayShortQuery":"Best 3-5 word query with item type","suggestedSalePrice":45,"resellerTip":"What to check on tag/stitching before buying"}'
  ].join("\n");
}

function applyEvidenceResult(parsed, fallbackQuery, primaryBase64) {
  const candidates = Array.isArray(parsed.candidateQueries) ? parsed.candidateQueries : [];
  const primaryRaw = parsed.ebayShortQuery
    || (candidates[0] && candidates[0].query)
    || parsed.itemName
    || fallbackQuery;

  const cleanQuery = updateCompLinks(primaryRaw, { keepCandidates: true });
  renderCandidatePills(candidates, cleanQuery);
  renderEvidenceReport(parsed);

  const titleText = parsed.itemName || cleanQuery;
  const suggestedNum = Number(parsed.suggestedSalePrice) || 0;
  const brandVal = (parsed.brand && String(parsed.brand).trim()) || extractBrandFromText(titleText + " " + cleanQuery);
  const categoryVal = (parsed.category && String(parsed.category).trim()) || "";
  const eraVal = extractEraFromText(parsed.estimatedEra || titleText);
  const rnVal = extractRnFromText(parsed.tagOrStyleCodes || "");

  // Sync detected condition to dropdown
  const validConds = ["new", "like_new", "good", "fair", "poor"];
  const detectedCond = String(parsed.estimatedCondition || "").toLowerCase().trim();
  if (validConds.indexOf(detectedCond) >= 0 && $("conditionSelect")) {
    $("conditionSelect").value = detectedCond;
  }

  currentScanContext = {
    title: titleText,
    query: cleanQuery,
    brand: brandVal,
    category: categoryVal,
    eraTag: eraVal,
    rnCode: rnVal
  };

  if ($("itemTitleLabel")) $("itemTitleLabel").textContent = titleText;
  if (suggestedNum > 0 && $("salePriceInput")) {
    $("salePriceInput").value = suggestedNum.toFixed(2);
    setTargetPriceSourceBadge("Target: AI Estimate", "");
    calculateProfitAndMaxBuy();
  }

  saveRecentScan({
    title: titleText,
    query: cleanQuery,
    salePrice: suggestedNum,
    report: parsed
  });

  // Immediately scour local DB + SoldComps + eBay Browse for best candidate query
  fetchSoldComps(cleanQuery, {
    brand: brandVal,
    category: categoryVal,
    era: eraVal,
    rn: rnVal,
    condition: getSelectedCondition(),
    fallbackSuggested: suggestedNum
  });
  fetchEbayBrowseItems(cleanQuery);
  if (primaryBase64) {
    fetchEbayVisualMatches(primaryBase64, cleanQuery);
  }
}

async function callGeminiWithFallback(apiKey, parts) {
  const models = [GEMINI_PRIMARY_MODEL, GEMINI_FALLBACK_MODEL];
  let lastError = null;
  for (let i = 0; i < models.length; i++) {
    const model = models[i];
    try {
      const endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" +
        model + ":generateContent?key=" + encodeURIComponent(apiKey);
      const res = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          contents: [{ parts: parts }],
          generationConfig: { temperature: 0.1, response_mime_type: "application/json" }
        })
      });
      const payload = await res.json();
      if (!res.ok || payload.error) {
        throw new Error((payload.error && payload.error.message) || ("HTTP " + res.status));
      }
      if ($("modelBadge")) {
        $("modelBadge").textContent = i === 0 ? model : (model + " (fallback)");
      }
      const raw = (payload.candidates &&
        payload.candidates[0] &&
        payload.candidates[0].content &&
        payload.candidates[0].content.parts &&
        payload.candidates[0].content.parts[0] &&
        payload.candidates[0].content.parts[0].text) || "{}";
      return JSON.parse(raw.replace(/```json|```/gi, "").trim());
    } catch (err) {
      lastError = err;
    }
  }
  throw lastError || new Error("Gemini request failed");
}

async function analyzePhotoWithGemini(file) {
  const apiKey = localStorage.getItem(GEMINI_KEY_STORAGE) || "";
  if (!apiKey) {
    if ($("settingsModal")) $("settingsModal").classList.remove("hidden");
    return;
  }

  const compressed = await compressImageFile(file, 1400, 0.88);
  if ($("previewImg")) $("previewImg").src = compressed.dataUrl;
  if ($("previewWrap")) $("previewWrap").classList.remove("hidden");
  if ($("loaderBox")) $("loaderBox").classList.remove("hidden");
  if ($("loaderText")) $("loaderText").textContent = "Inspecting visual & tag evidence...";

  try {
    const parsed = await callGeminiWithFallback(apiKey, [
      { text: buildEvidencePrompt(false) },
      { inline_data: { mime_type: compressed.mimeType, data: compressed.base64 } }
    ]);
    applyEvidenceResult(parsed, $("searchQueryInput") ? $("searchQueryInput").value : "", compressed.base64);
  } catch (err) {
    if ($("resellerTip")) $("resellerTip").textContent = "Scan error: " + err.message;
  } finally {
    if ($("loaderBox")) $("loaderBox").classList.add("hidden");
  }
}

async function applySlotCompressed(slotKey, compressed) {
  multiPhotos[slotKey] = compressed;
  const cap = slotKey.charAt(0).toUpperCase() + slotKey.slice(1);
  if ($("thumb" + cap)) {
    $("thumb" + cap).src = compressed.dataUrl;
    $("thumb" + cap).classList.remove("hidden");
  }
  if ($("status" + cap)) $("status" + cap).textContent = "Photo ready ✓";
  if ($("slotLabel" + cap)) $("slotLabel" + cap).classList.add("filled");
  updateMultiScanButton();
}

async function handleSlotSelect(slotKey, file) {
  if (!file) return;
  const maxDim = slotKey === "tag" ? 1800 : 1280;
  const compressed = await compressImageFile(file, maxDim, 0.9);
  await applySlotCompressed(slotKey, compressed);
}

function updateMultiScanButton() {
  const btn = $("runMultiScanBtn");
  if (!btn) return;
  const count = Object.values(multiPhotos).filter(Boolean).length;
  if (count > 0) {
    btn.classList.remove("hidden");
    btn.textContent = "✨ Analyze Attached Photos (" + count + ")";
  } else {
    btn.classList.add("hidden");
  }
}

function clearMultiPhotos() {
  ["tag", "front", "back"].forEach(function (key) {
    multiPhotos[key] = null;
    const cap = key.charAt(0).toUpperCase() + key.slice(1);
    if ($("thumb" + cap)) {
      $("thumb" + cap).classList.add("hidden");
      $("thumb" + cap).src = "";
    }
    if ($("status" + cap)) $("status" + cap).textContent = "No photo";
    if ($("slotLabel" + cap)) $("slotLabel" + cap).classList.remove("filled");
    if ($("input" + cap + "Cam")) $("input" + cap + "Cam").value = "";
    if ($("input" + cap + "File")) $("input" + cap + "File").value = "";
  });
  updateMultiScanButton();
}

function stopCameraStream() {
  if (activeCamStream) {
    activeCamStream.getTracks().forEach(function (t) { t.stop(); });
    activeCamStream = null;
  }
  if ($("camVideo")) {
    $("camVideo").srcObject = null;
  }
}

function closeCameraModal() {
  stopCameraStream();
  activeCamTarget = null;
  if ($("cameraModal")) $("cameraModal").classList.add("hidden");
}

async function openCameraForTarget(target) {
  activeCamTarget = target;
  const labelMap = {
    quick: "📷 Quick Item Photo",
    tag: "📷 Snap 1. Tag / RN#",
    front: "📷 Snap 2. Front",
    back: "📷 Snap 3. Back"
  };
  if ($("camModalTitle")) $("camModalTitle").textContent = labelMap[target] || "📷 Take Photo";
  if ($("camStatusText")) $("camStatusText").textContent = "Starting camera...";
  if ($("cameraModal")) $("cameraModal").classList.remove("hidden");

  const isMobile = /Android|iPhone|iPad|iPod/i.test(navigator.userAgent || "");
  if (isMobile && target !== "quick") {
    const cap = target.charAt(0).toUpperCase() + target.slice(1);
    const camInput = $("input" + cap + "Cam");
    if (camInput) {
      closeCameraModal();
      camInput.click();
      return;
    }
  }

  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    setTimeout(function () {
      const savedTarget = activeCamTarget;
      closeCameraModal();
      if (savedTarget === "quick" && $("cameraInput")) $("cameraInput").click();
      else if (savedTarget && $("input" + savedTarget.charAt(0).toUpperCase() + savedTarget.slice(1) + "Cam")) {
        $("input" + savedTarget.charAt(0).toUpperCase() + savedTarget.slice(1) + "Cam").click();
      }
    }, 450);
    return;
  }

  try {
    stopCameraStream();
    activeCamStream = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: { ideal: "environment" } },
      audio: false
    });
    if ($("camVideo")) {
      $("camVideo").srcObject = activeCamStream;
    }
    if ($("camStatusText")) $("camStatusText").textContent = "Ready — tap Snap Photo to capture.";
  } catch (err) {
    if ($("camStatusText")) {
      $("camStatusText").textContent = "Camera unavailable (" + err.message + "). Opening camera picker...";
    }
    setTimeout(function () {
      const savedTarget = activeCamTarget;
      closeCameraModal();
      if (savedTarget === "quick" && $("cameraInput")) $("cameraInput").click();
      else if (savedTarget && $("input" + savedTarget.charAt(0).toUpperCase() + savedTarget.slice(1) + "Cam")) {
        $("input" + savedTarget.charAt(0).toUpperCase() + savedTarget.slice(1) + "Cam").click();
      }
    }, 650);
  }
}

async function captureFromCameraModal() {
  const video = $("camVideo");
  const canvas = $("camCanvas");
  const target = activeCamTarget;
  if (!video || !canvas || !target || !video.videoWidth) return;

  canvas.width = video.videoWidth;
  canvas.height = video.videoHeight;
  canvas.getContext("2d").drawImage(video, 0, 0, canvas.width, canvas.height);
  const rawDataUrl = canvas.toDataURL("image/jpeg", 0.92);

  closeCameraModal();

  if (target === "quick") {
    const compressed = await compressDataUrl(rawDataUrl, 1400, 0.88);
    const blob = await (await fetch(compressed.dataUrl)).blob();
    const file = new File([blob], "quick-scan.jpg", { type: "image/jpeg" });
    analyzePhotoWithGemini(file);
  } else {
    const maxDim = target === "tag" ? 1800 : 1280;
    const compressed = await compressDataUrl(rawDataUrl, maxDim, 0.9);
    await applySlotCompressed(target, compressed);
  }
}

async function runMultiAngleScan() {
  const apiKey = localStorage.getItem(GEMINI_KEY_STORAGE) || "";
  if (!apiKey) {
    if ($("settingsModal")) $("settingsModal").classList.remove("hidden");
    return;
  }

  const parts = [{ text: buildEvidencePrompt(true) }];
  const labels = {
    tag: "PHOTO 1 - NECK / CARE TAG & RN# CLOSE-UP:",
    front: "PHOTO 2 - FRONT VIEW OF GARMENT:",
    back: "PHOTO 3 - BACK VIEW OF GARMENT:"
  };

  let attachedCount = 0;
  let firstPreview = null;
  let primaryBase64 = null;

  ["tag", "front", "back"].forEach(function (key) {
    if (multiPhotos[key]) {
      attachedCount++;
      if (!firstPreview) firstPreview = multiPhotos[key].dataUrl;
      if (!primaryBase64) primaryBase64 = multiPhotos[key].base64;
      parts.push({ text: labels[key] });
      parts.push({
        inline_data: {
          mime_type: multiPhotos[key].mimeType,
          data: multiPhotos[key].base64
        }
      });
    }
  });

  if (attachedCount === 0) return;

  if (firstPreview && $("previewImg")) $("previewImg").src = firstPreview;
  if ($("previewWrap")) $("previewWrap").classList.remove("hidden");
  if ($("loaderBox")) $("loaderBox").classList.remove("hidden");
  if ($("loaderText")) $("loaderText").textContent = "Cross-checking " + attachedCount + " angle(s) for evidence...";

  try {
    const parsed = await callGeminiWithFallback(apiKey, parts);
    applyEvidenceResult(parsed, $("searchQueryInput") ? $("searchQueryInput").value : "", primaryBase64);
  } catch (err) {
    if ($("resellerTip")) $("resellerTip").textContent = "Multi-angle scan error: " + err.message;
  } finally {
    if ($("loaderBox")) $("loaderBox").classList.add("hidden");
  }
}

function initApp() {
  if ($("modelBadge")) $("modelBadge").textContent = GEMINI_PRIMARY_MODEL;
  if ($("apiKeyInput")) $("apiKeyInput").value = localStorage.getItem(GEMINI_KEY_STORAGE) || "";

  if ($("openSettingsBtn") && $("settingsModal")) {
    $("openSettingsBtn").addEventListener("click", function () {
      $("settingsModal").classList.remove("hidden");
    });
  }
  if ($("cancelSettingsBtn") && $("settingsModal")) {
    $("cancelSettingsBtn").addEventListener("click", function () {
      $("settingsModal").classList.add("hidden");
    });
  }
  if ($("saveSettingsBtn") && $("settingsModal")) {
    $("saveSettingsBtn").addEventListener("click", function () {
      const val = $("apiKeyInput") ? $("apiKeyInput").value.trim() : "";
      localStorage.setItem(GEMINI_KEY_STORAGE, val);
      $("settingsModal").classList.add("hidden");
    });
  }

  if ($("quickCamBtn")) {
    $("quickCamBtn").addEventListener("click", function () {
      openCameraForTarget("quick");
    });
  }
  if ($("cameraInput")) {
    $("cameraInput").addEventListener("change", function (e) {
      if (e.target.files && e.target.files[0]) analyzePhotoWithGemini(e.target.files[0]);
    });
  }
  if ($("galleryInput")) {
    $("galleryInput").addEventListener("change", function (e) {
      if (e.target.files && e.target.files[0]) analyzePhotoWithGemini(e.target.files[0]);
    });
  }

  document.querySelectorAll("[data-cam-slot]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      const slot = btn.getAttribute("data-cam-slot");
      if (slot) openCameraForTarget(slot);
    });
  });

  ["Tag", "Front", "Back"].forEach(function (cap) {
    const key = cap.toLowerCase();
    if ($("input" + cap + "Cam")) {
      $("input" + cap + "Cam").addEventListener("change", function (e) {
        if (e.target.files && e.target.files[0]) handleSlotSelect(key, e.target.files[0]);
      });
    }
    if ($("input" + cap + "File")) {
      $("input" + cap + "File").addEventListener("change", function (e) {
        if (e.target.files && e.target.files[0]) handleSlotSelect(key, e.target.files[0]);
      });
    }
  });

  if ($("closeCamBtn")) {
    $("closeCamBtn").addEventListener("click", closeCameraModal);
  }
  if ($("snapPhotoBtn")) {
    $("snapPhotoBtn").addEventListener("click", captureFromCameraModal);
  }

  if ($("clearMultiBtn")) {
    $("clearMultiBtn").addEventListener("click", clearMultiPhotos);
  }
  if ($("runMultiScanBtn")) {
    $("runMultiScanBtn").addEventListener("click", runMultiAngleScan);
  }

  if ($("searchBtn")) {
    $("searchBtn").addEventListener("click", function () {
      const currentVal = $("searchQueryInput") ? $("searchQueryInput").value : "";
      const q = updateCompLinks(currentVal);
      currentScanContext = {
        title: q,
        query: q,
        brand: extractBrandFromText(q),
        eraTag: extractEraFromText(q),
        rnCode: extractRnFromText(q)
      };
      if ($("itemTitleLabel")) $("itemTitleLabel").textContent = q;
      const saleVal = parseFloat($("salePriceInput") && $("salePriceInput").value) || 0;
      saveRecentScan({
        title: q,
        query: q,
        salePrice: saleVal,
        report: null
      });
      fetchSoldComps(q, {
        brand: currentScanContext.brand,
        era: currentScanContext.eraTag,
        rn: currentScanContext.rnCode
      });
      fetchEbayBrowseItems(q);
    });
  }

  if ($("searchQueryInput")) {
    $("searchQueryInput").addEventListener("keydown", function (e) {
      if (e.key === "Enter" && $("searchBtn")) {
        e.preventDefault();
        $("searchBtn").click();
      }
    });
  }

  if ($("refreshLiveCompsBtn")) {
    $("refreshLiveCompsBtn").addEventListener("click", function () {
      fetchSoldComps(currentQuery, {
        refresh: true,
        brand: currentScanContext.brand,
        category: currentScanContext.category,
        era: currentScanContext.eraTag,
        rn: currentScanContext.rnCode
      });
    });
  }

  if ($("scourAllBtn")) {
    $("scourAllBtn").addEventListener("click", function () {
      fetchSoldComps(currentQuery, {
        refresh: true,
        scour: true,
        brand: currentScanContext.brand,
        category: currentScanContext.category,
        era: currentScanContext.eraTag,
        rn: currentScanContext.rnCode
      });
      fetchEbayBrowseItems(currentQuery);
    });
  }

  if ($("conditionSelect")) {
    $("conditionSelect").addEventListener("change", function () {
      // Re-evaluates condition-adjusted price from cached DB comps (no API credits spent)
      fetchSoldComps(currentQuery, {
        brand: currentScanContext.brand,
        category: currentScanContext.category,
        era: currentScanContext.eraTag,
        rn: currentScanContext.rnCode,
        condition: getSelectedCondition()
      });
    });
  }

  if ($("toggleLogSaleBtn")) {
    $("toggleLogSaleBtn").addEventListener("click", function () { toggleLogSaleDrawer(); });
  }
  if ($("closeLogSaleBtn")) {
    $("closeLogSaleBtn").addEventListener("click", function () { toggleLogSaleDrawer(false); });
  }
  if ($("saveSaleBtn")) {
    $("saveSaleBtn").addEventListener("click", submitActualSale);
  }
  ["logBuyCostInput", "logSoldPriceInput", "logFeesInput", "logShippingInput"].forEach(function (id) {
    if ($(id)) {
      $(id).addEventListener("input", updateLogSaleNetPreview);
    }
  });

  if ($("tabRecentBtn") && $("tabSalesBtn")) {
    $("tabRecentBtn").addEventListener("click", function () {
      $("tabRecentBtn").classList.add("active-tab");
      $("tabSalesBtn").classList.remove("active-tab");
      if ($("recentScansList")) $("recentScansList").classList.remove("hidden");
      if ($("mySalesPanel")) $("mySalesPanel").classList.add("hidden");
    });
    $("tabSalesBtn").addEventListener("click", function () {
      $("tabSalesBtn").classList.add("active-tab");
      $("tabRecentBtn").classList.remove("active-tab");
      if ($("recentScansList")) $("recentScansList").classList.add("hidden");
      if ($("mySalesPanel")) $("mySalesPanel").classList.remove("hidden");
      fetchMySales();
    });
  }

  ["buyCostInput", "salePriceInput", "shippingInput", "targetProfitInput"].forEach(function (id) {
    if ($(id)) {
      $(id).addEventListener("input", function () {
        if (id === "salePriceInput") setTargetPriceSourceBadge("Target Price: Manual", "");
        calculateProfitAndMaxBuy();
      });
    }
  });

  ["soldCountInput", "activeCountInput"].forEach(function (id) {
    if ($(id)) {
      $(id).addEventListener("input", calculateSellThroughRate);
    }
  });

  if ($("strParseBtn") && $("strQuickPasteInput")) {
    $("strParseBtn").addEventListener("click", function () {
      parseSoldActiveFromText($("strQuickPasteInput").value);
    });
    $("strQuickPasteInput").addEventListener("keydown", function (e) {
      if (e.key === "Enter") {
        e.preventDefault();
        parseSoldActiveFromText($("strQuickPasteInput").value);
      }
    });
  }

  if ($("clearHistoryBtn")) {
    $("clearHistoryBtn").addEventListener("click", clearRecentScans);
  }

  const initialQuery = $("searchQueryInput") ? $("searchQueryInput").value : "Nike swoosh brown t-shirt";
  updateCompLinks(initialQuery);
  currentScanContext = {
    title: initialQuery,
    query: currentQuery,
    brand: extractBrandFromText(initialQuery),
    category: "",
    eraTag: extractEraFromText(initialQuery),
    rnCode: extractRnFromText(initialQuery)
  };
  checkJavaBackend();
  calculateProfitAndMaxBuy();
  calculateSellThroughRate();
  renderRecentScans();
}

if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", initApp);
} else {
  initApp();
}
