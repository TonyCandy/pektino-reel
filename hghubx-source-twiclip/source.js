/**
 * HGhubX v1 视频源插件：twiclip.app（X/Twitter 视频榜）
 *
 * 探站结论（与网页客户端同源的真实接口）：
 *   GET  /api/clips?board={heat|1d|7d|30d|newest|all}&q=&duration=&likes=0&sort=rank&offset={n}
 *        -> { total, items: [{ id, rank, likes, views, duration_seconds, page }] }
 *        每页固定 40 条（newest 为 20 条），offset 为条目偏移。
 *   POST /api/favorites  body: ["<id>"] -> { total, items: [...] }  （按 id 反查，详情/播放冷启动用）
 *   GET  /media/cover/{id}  -> 明文封面（JPEG/PNG）
 *   GET  /media/video/{id}  -> 302 跳转 video.twimg.com 的真实 MP4
 *
 * 上游本身没有标题、作者、简介字段，卡片标题按「来源域名 + 点赞数/时长」确定性生成，
 * 简介汇总点赞、浏览、时长；#save 是独立的收录工具页，不是可翻页列表，故未接入。
 */
"use strict";

var BASE = "https://twiclip.app";
var UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
var BOARDS = { heat: 1, "1d": 1, "7d": 1, "30d": 1, newest: 1, all: 1 };
var MAX_SIZE = 40;

/* ------------------------------ 基础工具 ------------------------------ */

function toInt(v) {
  var n = parseInt(v, 10);
  return isNaN(n) || n < 0 ? 0 : n;
}

function clampPage(page) {
  var p = Math.floor(Number(page) || 1);
  return p >= 1 ? p : 1;
}

function clampSize(size) {
  var s = Math.floor(Number(size) || 20);
  if (!(s >= 1)) s = 20;
  return Math.min(MAX_SIZE, Math.max(1, s));
}

function emptyPage(req) {
  return {
    items: [],
    pagination: { page: clampPage(req && req.page), pages: 0, size: clampSize(req && req.size), total: 0 }
  };
}

function fmtDuration(sec) {
  var s = toInt(sec);
  if (s <= 0) return "";
  var h = Math.floor(s / 3600);
  var m = Math.floor((s % 3600) / 60);
  var r = s % 60;
  if (h > 0) return h + ":" + String(m).padStart(2, "0") + ":" + String(r).padStart(2, "0");
  return m + ":" + String(r).padStart(2, "0");
}

function fmtCount(n) {
  var v = toInt(n);
  if (v < 1000) return String(v);
  if (v < 10000) return String(v).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  var w = v / 10000;
  return (w >= 100 ? String(Math.round(w)) : w.toFixed(1).replace(/\.0$/, "")) + "万";
}

function hostOf(page) {
  var m = /^https?:\/\/([^\/?#]+)/i.exec(String(page || ""));
  if (!m) return "twiclip.app";
  return String(m[1]).replace(/^www\./i, "").toLowerCase();
}

/* --------------------------- 字符串 ID 4 桶映射 --------------------------- */

var BUCKET_COUNT = 4;
var BUCKET_LIMIT = 250;

function slugToId(slug) {
  var hex = host.crypto.sha256Hex(String(slug || "").trim());
  var id = parseInt(hex.slice(0, 13), 16);
  return id > 0 ? id : 1;
}

function readBucket(key) {
  try {
    var map = JSON.parse(host.storage.get(key) || "{}");
    return map && typeof map === "object" ? map : {};
  } catch (e) {
    return {};
  }
}

/** 落盘 id -> 原始字符串的映射；同哈希冲突时向后探测，重复调用结果稳定。 */
function saveSlugMapping(slug) {
  var s = String(slug || "").trim();
  if (!s) return 0;
  var baseId = slugToId(s);
  var id = baseId;
  var key = "";
  var map = null;
  for (var probe = 0; probe < 8; probe++) {
    id = baseId + probe;
    key = "sm_" + (id % BUCKET_COUNT);
    map = readBucket(key);
    if (!map[String(id)] || map[String(id)] === s) break;
  }
  if (map[String(id)] === s) return id;
  delete map[String(id)];
  map[String(id)] = s;
  var keys = Object.keys(map);
  while (keys.length > BUCKET_LIMIT) delete map[keys.shift()];
  host.storage.set(key, JSON.stringify(map));
  return id;
}

function resolveSlugById(id) {
  var n = Math.floor(Number(id));
  if (!(n > 0)) return "";
  var map = readBucket("sm_" + (n % BUCKET_COUNT));
  return String(map[String(n)] || "");
}

/* ------------------------------- 接口请求 ------------------------------- */

function request(path, method, body) {
  var headers = {
    "Accept": "application/json",
    "User-Agent": UA,
    "Referer": BASE + "/"
  };
  if (body) headers["Content-Type"] = "application/json";
  return host.fetchAsync({
    url: BASE + path,
    method: method || "GET",
    headers: headers,
    body: body || undefined,
    timeoutMs: 15000
  }).then(function (res) {
    if (!res || !res.ok) throw new Error("HTTP " + (res ? res.status : "0") + "（TwiClip 接口请求失败）");
    try {
      return JSON.parse(String(res.text || ""));
    } catch (e) {
      throw new Error("TwiClip 接口返回了无法解析的数据");
    }
  });
}

function getJson(path) {
  return request(path, "GET", null);
}

/* ------------------------------- 数据映射 ------------------------------- */

function baseMeta(it) {
  var likes = toInt(it.likes);
  var views = toInt(it.views);
  var dur = Math.round(Number(it.duration_seconds) || 0);
  var source = hostOf(it.page);
  var title = "推特视频 · " + source;
  if (likes > 0) title += " · " + fmtCount(likes) + " 赞";
  else if (dur > 0) title += " · " + fmtDuration(dur);
  var parts = ["来源 " + source];
  if (views > 0) parts.push(fmtCount(views) + " 次浏览");
  if (likes > 0) parts.push(fmtCount(likes) + " 赞");
  if (dur > 0) parts.push("时长 " + fmtDuration(dur));
  var tags = ["推特视频"];
  if (source && source !== "twiclip.app") tags.push(source);
  var author = { id: slugToId("author:" + source), name: source };
  return {
    slug: String(it.id || ""),
    source: source,
    likes: likes,
    views: views,
    duration: dur,
    title: title,
    description: parts.join(" · "),
    tags: tags,
    author: author
  };
}

function toCard(it) {
  if (!it || !it.id) return null;
  var m = baseMeta(it);
  var id = saveSlugMapping(m.slug);
  return {
    id: id,
    title: m.title,
    cover: BASE + "/media/cover/" + encodeURIComponent(m.slug),
    description: m.description + (toInt(it.rank) > 0 ? " · 榜单第 " + toInt(it.rank) + " 位" : ""),
    tags: m.tags,
    score: 0,
    episode_count: 1,
    total_episodes: 1,
    duration: fmtDuration(m.duration),
    hot: m.views,
    like_count: m.likes,
    collect_count: 0,
    comment_count: 0,
    is_finished: true,
    is_original: 0,
    author: m.author
  };
}

/* ------------------------------- 列表逻辑 ------------------------------- */

function listPage(board, q, req) {
  var page = clampPage(req && req.page);
  var size = clampSize(req && req.size);
  var offset = (page - 1) * size;
  var path = "/api/clips?board=" + encodeURIComponent(board) +
    "&q=" + encodeURIComponent(q || "") +
    "&duration=&likes=0&sort=rank&offset=" + offset;
  return getJson(path).then(function (data) {
    var total = toInt(data && data.total);
    var pages = Math.ceil(total / size);
    if (page > pages) {
      return { items: [], pagination: { page: page, pages: pages, size: size, total: total } };
    }
    var raw = data && Array.isArray(data.items) ? data.items : [];
    var items = [];
    var seen = {};
    for (var i = 0; i < raw.length && items.length < size; i++) {
      var card = toCard(raw[i]);
      if (!card || seen[card.id]) continue;
      seen[card.id] = 1;
      items.push(card);
    }
    return { items: items, pagination: { page: page, pages: pages, size: size, total: total } };
  });
}

function fetchItem(slug) {
  return request("/api/favorites", "POST", JSON.stringify([slug])).then(function (data) {
    var it = data && Array.isArray(data.items) ? data.items[0] : null;
    if (!it || String(it.id || "") !== slug) {
      throw new Error("TwiClip 未返回该视频（编号：" + slug + "），可能已被移除");
    }
    return it;
  });
}

function requireSlug(id) {
  var slug = resolveSlugById(id);
  if (!slug) throw new Error("未知视频编号：" + id + "，请返回列表重新打开");
  return slug;
}

/**
 * 站点 /media/video/{id} 只会 302 到 video.twimg.com 的真实 MP4。
 * 这里手动跟随一次，拿到带 .mp4 后缀的直链，避免播放器因 302/无扩展名而 media_load_failed。
 * 解析失败时退回站点跳转地址（仍在 mediaOrigins 内）。
 */
function videoUrlOf(slug) {
  var fallback = BASE + "/media/video/" + encodeURIComponent(slug);
  return host.fetchAsync({
    url: fallback,
    method: "GET",
    headers: { "User-Agent": UA, "Referer": BASE + "/", "Range": "bytes=0-1" },
    redirect: "manual",
    timeoutMs: 15000
  }).then(function (res) {
    var h = (res && res.headers) || {};
    var loc = h.location || h.Location || "";
    if (res && res.status >= 300 && res.status < 400 && /^https:\/\//i.test(String(loc))) {
      return String(loc);
    }
    return fallback;
  }).catch(function () {
    return fallback;
  });
}

/* -------------------------------- 导出方法 -------------------------------- */

var source = {
  init: function () {
    return { ok: true };
  },

  /** 首页 = 热度榜 */
  home: function (req) {
    return listPage("heat", "", req);
  },

  /** 分类：cate 直接对应站点 board（heat/1d/7d/30d/newest/all） */
  category: function (req) {
    var cate = String((req && req.cate) || "").trim();
    if (!BOARDS[cate]) return Promise.resolve(emptyPage(req));
    return listPage(cate, "", req);
  },

  /** 搜索：站点 /api/clips?q= 为真实服务端过滤（按来源页/编号匹配，中文无标题可搜） */
  search: function (req) {
    var q = String((req && req.q) || "").trim();
    if (!q) {
      var empty = emptyPage(req);
      empty.keyword = q;
      return Promise.resolve(empty);
    }
    return listPage("all", q, req).then(function (page) {
      page.keyword = q;
      return page;
    });
  },

  /** 详情：id 反查原始字符串 -> /api/favorites 取单条真实元数据（冷沙箱可用） */
  detail: function (req) {
    var id = Math.floor(Number(req && req.id));
    var slug = requireSlug(id);
    return fetchItem(slug).then(function (it) {
      var m = baseMeta(it);
      return {
        id: id,
        title: m.title,
        description: m.description,
        cover: BASE + "/media/cover/" + encodeURIComponent(slug),
        tags: m.tags,
        score: 0,
        episode_count: 1,
        total_episodes: 1,
        episodes: [{ ep_num: 1, title: "正片", duration: m.duration, status: 1 }],
        counts: { collect: 0, comment: 0, hot: m.views, like: m.likes },
        author: m.author,
        is_finished: true,
        is_original: 0,
        duration: m.duration
      };
    });
  },

  /** 播放：单集，/media/video/{id} 由站点 302 到 video.twimg.com 的真实 MP4 */
  playback: function (req) {
    var id = Math.floor(Number(req && req.id));
    var ep = Math.floor(Number(req && req.ep) || 1);
    var slug = requireSlug(id);
    if (ep !== 1) throw new Error("集号越界：TwiClip 每条视频只有 1 集（请求第 " + ep + " 集）");
    return fetchItem(slug).then(function (it) {
      var m = baseMeta(it);
      return videoUrlOf(slug).then(function (url) {
        return {
          id: id,
          ep: 1,
          ep_num: 1,
          title: m.title,
          duration: m.duration,
          video_url: url,
          streams: { main: url }
        };
      });
    });
  }
};

module.exports = source;
