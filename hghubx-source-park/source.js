/**
 * HGhubX v1 视频源插件：flj-park.com（福利姬Park / X 推文视频聚合）
 *
 * 站点数据全部来自同源 JSON API（网页客户端的 /static/app.js 即调用这些接口）：
 *   GET /api/feed?sort={hot|new}&type={video|photo|all}&lang=&area=&city=&q=&code=&offset=
 *     -> { items:[{ id, code, name, body, ts, views, city, media:[{image, src, width, height}] }], total, areas, places }
 *   每页固定 24 条；type=video 由服务端过滤出可播放的视频推文（其它是纯图文）。
 *   站点没有单条详情接口，因此列表里把「推文 ID 后 15 位 -> 创作者 code」写入持久化分桶映射，
 *   详情/播放再用 code 拉该创作者的最新视频列表取新鲜直链（twimg 直链不经过站点代理）。
 */
"use strict";

const BASE = "https://flj-park.com";
const PAGE_SIZE = 24; // 站点 /api/feed 固定每页 24 条，没有 size/per_page 参数
const SORT_KEYS = { hot: 1, new: 1 };
const AREAS = ["华北", "东北", "华东", "华中", "华南", "西南", "西北", "港澳台", "海外", "全国", "其他", "未标注"];
const UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

/* ---------------------------------------------------------------- 基础工具 */

/** 业务向错误：客户端会原样展示给用户 */
function makeUserError(msg) {
  const e = new Error(String(msg));
  e.code = "APP_ERROR";
  return e;
}

function toInt(v) {
  const n = parseInt(v, 10);
  return isNaN(n) ? 0 : n;
}

function clampPage(page) {
  const p = Math.floor(Number(page) || 1);
  return p >= 1 ? p : 1;
}

function clampSize(size) {
  const s = Math.floor(Number(size) || PAGE_SIZE);
  return s >= 1 ? s : PAGE_SIZE;
}

/** 同步 GET 并解析 JSON */
function apiGet(path, params, opts) {
  const cfg = opts || {};
  const timeoutMs = cfg.timeoutMs || 12000;
  const maxAttempts = cfg.attempts || 3;
  let qs = "";
  const keys = Object.keys(params || {});
  for (let i = 0; i < keys.length; i++) {
    const k = keys[i];
    const v = params[k];
    if (v === null || v === undefined || v === "") continue;
    qs += (qs ? "&" : "") + encodeURIComponent(k) + "=" + encodeURIComponent(String(v));
  }
  const url = BASE + path + (qs ? "?" + qs : "");
  let lastErr = null;
  let lastStatus = 0;
  // 站点在 Cloudflare 后面，偶发 5xx 或握手慢；同一请求最多尝试 maxAttempts 次（立即重试，不等待）
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    let res = null;
    try {
      res = host.fetch({
        url: url,
        method: "GET",
        headers: { Accept: "application/json", "User-Agent": UA },
        timeoutMs: timeoutMs,
      });
    } catch (e) {
      lastErr = String((e && e.message) || e);
      continue;
    }
    lastStatus = res ? res.status : 0;
    if (!res || !res.ok) {
      lastErr = "HTTP " + lastStatus;
      if (lastStatus >= 400 && lastStatus < 500) break; // 4xx 重试无意义
      continue;
    }
    try {
      return JSON.parse(res.text || "");
    } catch (e) {
      lastErr = "返回内容不是 JSON";
      continue;
    }
  }
  if (lastStatus === 503 || lastStatus === 502 || lastStatus === 504 || lastStatus === 0) {
    throw makeUserError("flj-park 站点暂时不可用（" + (lastStatus ? "HTTP " + lastStatus : "网络超时") + "），请稍后重试");
  }
  throw new Error("flj-park 接口请求失败（" + lastErr + "）");
}

/** 推文 ID（19 位字符串）-> 安全整数：取后 15 位（<= 1e15 < 2^53） */
function numericIdOf(tweetId) {
  const s = String(tweetId || "").replace(/[^0-9]/g, "");
  if (s.length < 6) return 0;
  const v = Number(s.slice(-15));
  return Number.isSafeInteger(v) && v > 0 ? v : 0;
}

/** 秒级时间戳 -> ISO 8601（不依赖 Date 的可用性） */
function isoFromSeconds(sec) {
  const s = toInt(sec);
  if (s <= 0) return undefined;
  const days = Math.floor(s / 86400);
  let rem = s - days * 86400;
  const hour = Math.floor(rem / 3600);
  rem -= hour * 3600;
  const minute = Math.floor(rem / 60);
  const second = rem - minute * 60;
  // Howard Hinnant 的 civil_from_days
  let z = days + 719468;
  const era = Math.floor(z / 146097);
  const doe = z - era * 146097;
  const yoe = Math.floor((doe - Math.floor(doe / 1460) + Math.floor(doe / 36524) - Math.floor(doe / 146096)) / 365);
  const doy = doe - (365 * yoe + Math.floor(yoe / 4) - Math.floor(yoe / 100));
  const mp = Math.floor((5 * doy + 2) / 153);
  const day = doy - Math.floor((153 * mp + 2) / 5) + 1;
  const month = mp + (mp < 10 ? 3 : -9);
  const year = yoe + era * 400 + (month <= 2 ? 1 : 0);
  const pad = (n) => (n < 10 ? "0" + n : String(n));
  return year + "-" + pad(month) + "-" + pad(day) + "T" + pad(hour) + ":" + pad(minute) + ":" + pad(second) + "Z";
}

/* ------------------------------------------------- 推文 ID <-> 创作者 code 映射
 * 站点没有单条详情接口：详情/播放只能按 code 拉该创作者的视频列表。
 * 映射写入宿主持久化存储（8 个分桶，单值 <= 32 KiB），列表渲染时写入、详情时读取。
 * 桶内按 ID 从小到大裁剪，先淘汰最早（最小 Twitter snowflake）的条目。
 */

const BUCKETS = 8;
const BUCKET_CAP = 900; // 每条 ~29 字节，900 条约 26 KB，留足 32 KiB 余量

function readBucket(i) {
  let raw = null;
  try {
    raw = host.storage.get("map" + i);
  } catch (e) {
    return {};
  }
  if (!raw) return {};
  try {
    const obj = JSON.parse(raw);
    return obj && typeof obj === "object" ? obj : {};
  } catch (e) {
    return {};
  }
}

function writeBucket(i, obj) {
  const keys = Object.keys(obj);
  if (keys.length > BUCKET_CAP) {
    keys.sort((a, b) => Number(a) - Number(b));
    while (keys.length > BUCKET_CAP) delete obj[keys.shift()];
  }
  try {
    host.storage.set("map" + i, JSON.stringify(obj));
  } catch (e) {
    // 存储写失败不影响本次返回数据，只影响之后的详情查找
  }
}

/** 一次列表渲染内批量读写的写入器 */
function openStore() {
  const cache = {};
  const dirty = {};
  function bucket(i) {
    if (!(i in cache)) cache[i] = readBucket(i);
    return cache[i];
  }
  return {
    /** 写入并返回稳定的卡片 ID（同 code 复用，不同 code 冲突时顺延） */
    put: function (num, code) {
      let id = num;
      for (let step = 0; step < 4; step++) {
        const b = id % BUCKETS;
        const map = bucket(b);
        const cur = map[id];
        if (cur === undefined) {
          map[id] = code;
          dirty[b] = 1;
          return id;
        }
        if (cur === code) return id;
        id += 1;
      }
      return num;
    },
    get: function (id) {
      const b = id % BUCKETS;
      const v = bucket(b)[id];
      return typeof v === "string" ? v : "";
    },
    flush: function () {
      for (let i = 0; i < BUCKETS; i++) {
        if (dirty[i]) writeBucket(i, cache[i]);
      }
    },
  };
}

/* ------------------------------------------------------------------ 数据映射 */

/**
 * 去掉孤立代理项（lone surrogate）。
 * 客户端用 serde_json 反序列化插件返回值，而 serde_json 会拒绝 "\ud83e" 这类孤立转义，
 * 表现为首页/频道整页报 SRC_PARSE。X 推文正文里 emoji 很多，截断时劈开代理对就会踩到。
 */
function stripLoneSurrogates(s) {
  let out = "";
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c >= 0xd800 && c <= 0xdbff) {
      const n = s.charCodeAt(i + 1);
      if (n >= 0xdc00 && n <= 0xdfff) {
        out += s.charAt(i) + s.charAt(i + 1);
        i++;
      }
      continue; // 孤立高代理项丢弃
    }
    if (c >= 0xdc00 && c <= 0xdfff) continue; // 孤立低代理项丢弃
    out += s.charAt(i);
  }
  return out;
}

function cleanText(s, max) {
  let t = stripLoneSurrogates(String(s === null || s === undefined ? "" : s));
  t = t.replace(/[\u0000-\u001f\u007f]+/g, " ");
  t = t.replace(/\s+/g, " ").trim();
  if (max && t.length > max) {
    t = t.slice(0, max);
    const last = t.charCodeAt(t.length - 1);
    if (last >= 0xd800 && last <= 0xdbff) t = t.slice(0, -1); // 别把代理对劈两半
    t += "…";
  }
  return t;
}

function authorName(item) {
  return cleanText(item.name, 24);
}

function titleOf(item) {
  const name = authorName(item);
  const body = cleanText(item.body, 40);
  if (body && name) return body + " · " + name;
  return name || body || "X 视频 #" + String(item.id).slice(-8);
}

function coverOf(item) {
  const list = Array.isArray(item.media) ? item.media : [];
  for (let i = 0; i < list.length; i++) {
    const m = list[i];
    if (m && typeof m.image === "string" && /^https:\/\//i.test(m.image)) return m.image;
  }
  return "";
}

/** 取可播放直链：优先 media[].src（video.twimg.com 的 MP4） */
function videoOf(item) {
  const list = Array.isArray(item.media) ? item.media : [];
  for (let i = 0; i < list.length; i++) {
    const m = list[i];
    if (m && typeof m.src === "string" && /^https:\/\//i.test(m.src)) return m.src;
  }
  return "";
}

function tagsOf(item) {
  const out = [];
  const city = cleanText(item.city, 16);
  if (city && city !== "未标注") out.push(city);
  return out;
}

function toCard(item, id) {
  return {
    id: id,
    title: titleOf(item),
    cover: coverOf(item),
    tags: tagsOf(item),
    score: 0,
    episode_count: 1,
    total_episodes: 1,
    hot: toInt(item.views),
    like_count: 0,
    collect_count: 0,
    comment_count: 0,
    is_finished: true,
    is_original: 0,
    created_at: isoFromSeconds(item.ts),
    author: { id: 0, name: authorName(item) || "X 用户" },
  };
}

function emptyPage(req) {
  const size = PAGE_SIZE;
  return { items: [], pagination: { page: clampPage(req && req.page), pages: 0, size: size, total: 0 } };
}

/* -------------------------------------------------------------------- 列表 */

function normalizeSort(sort) {
  return sort && SORT_KEYS[String(sort)] ? String(sort) : "hot";
}

/**
 * 拉一页视频列表。opts: { sort, area, city, q, code }
 * 服务端分页只有 offset，固定 24 条一页。
 */
function listFeed(opts, req) {
  const page = clampPage(req && req.page);
  const offset = (page - 1) * PAGE_SIZE;
  const data = apiGet("/api/feed", {
    sort: normalizeSort(opts.sort),
    type: "video",
    area: opts.area,
    city: opts.city,
    q: opts.q,
    code: opts.code,
    offset: offset,
  }, { timeoutMs: opts.timeoutMs, attempts: opts.attempts });

  const raw = Array.isArray(data.items) ? data.items : [];
  const total = toInt(data.total);
  const pages = total > 0 ? Math.ceil(total / PAGE_SIZE) : 0;
  const size = PAGE_SIZE;

  if (pages > 0 && page > pages) {
    return { items: [], pagination: { page: page, pages: pages, size: size, total: total } };
  }

  const store = openStore();
  const cards = [];
  const seen = {};
  for (let i = 0; i < raw.length; i++) {
    const item = raw[i];
    if (!item) continue;
    const num = numericIdOf(item.id);
    if (!num) continue;
    const code = cleanText(item.code, 16).toUpperCase();
    if (!code) continue;
    const id = store.put(num, code);
    if (seen[id]) continue;
    seen[id] = 1;
    cards.push(toCard(item, id));
  }
  store.flush();

  return { items: cards, pagination: { page: page, pages: pages, size: size, total: total } };
}

/* --------------------------------------------------------- 详情 / 播放解析 */

const creatorCache = {}; // code -> { at, items }

function fetchCreatorVideos(code) {
  const hit = creatorCache[code];
  const now = Math.floor(Date.now() / 1000);
  if (hit && now - hit.at < 300) return hit.items;

  const items = [];
  for (let page = 0; page < 4; page++) {
    const data = apiGet("/api/feed", {
      sort: "new",
      type: "video",
      code: code,
      offset: page * PAGE_SIZE,
    });
    const raw = Array.isArray(data.items) ? data.items : [];
    for (let i = 0; i < raw.length; i++) if (raw[i] && raw[i].id) items.push(raw[i]);
    if (raw.length < PAGE_SIZE) break;
  }
  creatorCache[code] = { at: now, items: items };
  return items;
}

/** 按卡片 ID 找到站点条目（列表映射 + 该创作者最新视频列表） */
function resolveItem(id) {
  if (!Number.isSafeInteger(id) || id <= 0) throw makeUserError("无效的影片编号");
  const store = openStore();
  const code = store.get(id);
  if (!code) throw makeUserError("找不到该影片的索引记录，请回到列表重新打开（ID：" + id + "）");

  const items = fetchCreatorVideos(code);
  for (let i = 0; i < items.length; i++) {
    const item = items[i];
    if (numericIdOf(item.id) === id) return { item: item, code: code };
  }
  throw makeUserError("未找到该影片，可能已被作者或站点删除（ID：" + id + "）");
}

function detailPayload(id, item) {
  const url = videoOf(item);
  const name = authorName(item);
  const city = cleanText(item.city, 16);
  const body = cleanText(item.body, 600);
  const parts = [];
  parts.push("来自 X 用户 " + (name ? "@" + name : "（未知）") + " 的视频。");
  if (city && city !== "未标注") parts.push("标注地区：" + city + "。");
  if (body) parts.push(body);
  parts.push("原推文 ID：" + String(item.id));

  return {
    id: id,
    title: titleOf(item),
    description: parts.join("\n"),
    cover: coverOf(item),
    tags: tagsOf(item),
    score: 0,
    episode_count: 1,
    total_episodes: 1,
    episodes: [{ ep_num: 1, title: titleOf(item), duration: 0, status: 1 }],
    counts: { collect: 0, comment: 0, hot: toInt(item.views), like: 0 },
    author: { id: 0, name: name || "X 用户" },
    video_url: url || undefined,
    is_finished: true,
    is_original: 0,
    duration: 0,
    created_at: isoFromSeconds(item.ts),
  };
}

/* -------------------------------------------------------------------- 导出 */

const source = {
  init: function () {
    return { ok: true };
  },

  /** 首页 = 最热视频 */
  home: function (req) {
    return listFeed({ sort: "hot" }, req);
  },

  /** 频道：'all' / 地区名（与站点「地区」筛选一致） */
  category: function (req) {
    const cate = cleanText(req && req.cate, 32);
    const sort = req && req.sort;
    if (!cate || cate === "all") return listFeed({ sort: sort }, req);
    if (SORT_KEYS[cate]) return listFeed({ sort: cate }, req); // 兼容把排序键当频道使用
    for (let i = 0; i < AREAS.length; i++) {
      if (AREAS[i] === cate) return listFeed({ sort: sort, area: cate }, req);
    }
    throw makeUserError("未知频道：" + cate);
  },

  /** 搜索：站点原生搜索（用户名 / 创作者 code / 正文关键词），只保留视频 */
  search: function (req) {
    const q = cleanText(req && req.q, 64);
    const page = clampPage(req && req.page);
    if (!q) {
      return { items: [], pagination: { page: page, pages: 0, size: PAGE_SIZE, total: 0 }, keyword: "" };
    }
    // 站点搜索是慢查询（实测 15～25 秒），必须用宿主允许的最大超时；
    // 两次尝试全部超时时给出可操作提示，而不是笼统的“数据异常”。
    let out = null;
    try {
      out = listFeed({ sort: "hot", q: q, timeoutMs: 20000, attempts: 2 }, req);
    } catch (e) {
      if (String((e && e.message) || "").indexOf("暂时不可用") >= 0) {
        throw makeUserError("搜索超时：flj-park 搜索接口响应很慢（通常 15～25 秒），请重试，或改用「热门 / 最新 / 地区」标签页浏览");
      }
      throw e;
    }
    out.keyword = q;
    return out;
  },

  /** 详情 */
  detail: function (req) {
    const id = req && (req.id !== undefined ? req.id : req.vod_id);
    const resolved = resolveItem(Number(id));
    return detailPayload(Number(id), resolved.item);
  },

  /** 相关推荐 = 同一创作者的其它视频 */
  related: function (req) {
    const id = Number(req && (req.id !== undefined ? req.id : req.vod_id));
    if (!Number.isSafeInteger(id) || id <= 0) return { items: [] };
    let code = "";
    try {
      code = openStore().get(id);
    } catch (e) {
      return { items: [] };
    }
    if (!code) return { items: [] };
    let items;
    try {
      items = fetchCreatorVideos(code);
    } catch (e) {
      return { items: [] };
    }
    const out = [];
    const seen = {};
    for (let i = 0; i < items.length && out.length < 12; i++) {
      const item = items[i];
      const num = numericIdOf(item.id);
      if (!num || num === id || seen[num]) continue;
      seen[num] = 1;
      out.push(toCard(item, num));
    }
    return { items: out };
  },

  /** 播放：重新按创作者拉新鲜直链，避免列表旧链接失效 */
  playback: function (req) {
    const id = Number(req && (req.id !== undefined ? req.id : req.vod_id));
    const ep = toInt(req && req.ep) || 1;
    if (ep !== 1) throw makeUserError("该视频只有 1 集");
    const resolved = resolveItem(id);
    const item = resolved.item;
    const url = videoOf(item);
    if (!url) throw makeUserError("这条推文没有可播放的视频地址（ID：" + id + "）");
    return {
      id: id,
      ep: 1,
      title: titleOf(item),
      duration: 0,
      video_url: url,
    };
  },
};

module.exports = source;
