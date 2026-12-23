/**
 * HGhubX v1 视频源插件：pektino.com（X/Twitter 视频收藏榜）
 *
 * 数据来自站点官方 JSON API（与网页客户端同源）：
 *   GET /api/media?range={timely|weekly|monthly|all}&page=&per_page=&category={标签code}&sort={favorite|pv|created}
 *     -> { items, currentPage, lastPage, total, perPage }
 *   GET /api/media?ids={数字id}            -> 数字 ID 反查（详情/播放不依赖列表映射）
 *   GET /api/media/{url_cd}?relative=true  -> 详情（含最新直链 url、tags 关系、relatives）
 *   GET /api/tags                          -> 标签表 [{id, code, name, name_zh_cn, ...}]
 *
 * 站点没有标题字段，卡片标题用 @推文账号 / #数字ID 构造；封面为 twimg 缩略图。
 * 播放直链始终经 ids 反查 + 详情接口取新鲜值，避免列表旧链接 403/404。
 */
"use strict";

const BASE = "https://pektino.com";
// range 合法值：timely=每日 / weekly=每周 / monthly=每月 / all=全部（未知值会被服务端按 all 处理）
const RANGES = { timely: 1, weekly: 1, monthly: 1, all: 1 };
// sort 合法值：favorite=收藏最多 / pv=播放最多 / created=最新发布
const SORTS = { favorite: 1, pv: 1, created: 1 };
const PER_PAGE_MAX = 50; // 站点前端固定用 50

/** 同步 GET 并解析 JSON；非 2xx 抛出带 HTTP 状态码前缀的错误（宿主按此识别）。 */
function apiGet(path, params) {
  const qs = [];
  for (const k in params) {
    const v = params[k];
    if (v !== null && v !== undefined && v !== "") {
      qs.push(encodeURIComponent(k) + "=" + encodeURIComponent(String(v)));
    }
  }
  const url = BASE + path + (qs.length ? "?" + qs.join("&") : "");
  const res = host.fetch({ url: url, timeoutMs: 15000 });
  if (!res.ok) throw new Error("HTTP " + res.status + "（列表接口请求失败）");
  try {
    return JSON.parse(res.text);
  } catch (e) {
    throw new Error("接口返回了无法解析的数据");
  }
}

function clampPage(page) {
  const p = Math.floor(Number(page) || 1);
  return p >= 1 ? p : 1;
}

function clampSize(size) {
  const s = Math.floor(Number(size) || 20);
  return Math.min(PER_PAGE_MAX, Math.max(1, s));
}

function toInt(v) {
  const n = parseInt(v, 10);
  return isNaN(n) ? 0 : n;
}

function fmtDuration(sec) {
  const s = toInt(sec);
  if (s <= 0) return "";
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  return h > 0 ? h + ":" + String(m).padStart(2, "0") + ":" + String(r).padStart(2, "0") : m + ":" + String(r).padStart(2, "0");
}

function titleOf(account, id) {
  return account ? "@" + account : "X视频 #" + id;
}

/** 站点条目 -> HGhubX VideoCard */
function toCard(m) {
  const account = m.tweet_account || "";
  return {
    id: m.id,
    title: titleOf(account, m.id),
    cover: m.thumbnail || "",
    tags: [],
    score: 0,
    episode_count: 1,
    total_episodes: 1,
    duration: fmtDuration(m.time),
    hot: toInt(m.pv),
    like_count: toInt(m.favorite),
    collect_count: 0,
    comment_count: toInt(m.commentCount),
    is_finished: true,
    is_original: 0,
    created_at: m.posted_at || undefined,
  };
}

function emptyPage(req) {
  return {
    items: [],
    pagination: { page: clampPage(req.page), pages: 0, size: clampSize(req.size), total: 0 },
  };
}

function pageOf(cards, req, total, lastPage) {
  const pages = Math.max(0, Math.floor(Number(lastPage) || 0));
  const page = clampPage(req.page);
  // 服务端对超出范围的页码仍会返回数据，这里按实际页数截断，避免把内容重复返回
  if (page > pages && pages > 0) {
    return { items: [], pagination: { page: page, pages: pages, size: clampSize(req.size), total: toInt(total) } };
  }
  return {
    items: cards,
    pagination: { page: page, pages: pages, size: clampSize(req.size), total: toInt(total) },
  };
}

/** 拉取一个列表页；opts: { range?, category?, sort? }
 * 注意：站点的 category（标签）过滤只在 range=all 时生效，带标签请求一律用 range=all。 */
function listMedia(opts, req) {
  const page = clampPage(req.page);
  const category = (opts.category || "").trim();
  const data = apiGet("/api/media", {
    range: category ? "all" : opts.range || "all",
    category: category,
    sort: opts.sort && SORTS[opts.sort] ? opts.sort : "favorite",
    page: page,
    per_page: clampSize(req.size),
  });
  const raw = Array.isArray(data.items) ? data.items : [];
  const seen = {};
  const cards = [];
  for (let i = 0; i < raw.length; i++) {
    const m = raw[i];
    if (!m || !(m.id > 0) || seen[m.id]) continue;
    seen[m.id] = 1;
    cards.push(toCard(m));
  }
  return pageOf(cards, req, data.total, data.lastPage);
}

/** 数字 ID 反查站点条目（含 url_cd 与直链兜底）；找不到明确报错，不回退到列表第一条。 */
function resolveById(id) {
  const data = apiGet("/api/media", { ids: id, per_page: 1 });
  const m = (Array.isArray(data.items) && data.items[0]) || null;
  if (!m || !(m.id > 0)) throw new Error("找不到影片（ID：" + id + "）");
  return m;
}

/** 按 url_cd 拉详情（返回最新直链、tags 关系、relatives）；失败返回 null 由调用方兜底。 */
function fetchFreshByUrlCd(urlCd) {
  try {
    const d = apiGet("/api/media/" + encodeURIComponent(urlCd), { relative: "true" });
    return d && d.url_cd ? d : null;
  } catch (e) {
    return null;
  }
}

/** 标签 id -> 本地化名称映射（详情里的 tags 是 {tag_id} 关系对象，需要翻译） */
function tagNameMap() {
  let list;
  try {
    list = apiGet("/api/tags", {});
  } catch (e) {
    return {};
  }
  const map = {};
  if (Array.isArray(list)) {
    for (let i = 0; i < list.length; i++) {
      const t = list[i];
      if (t && t.id > 0) map[t.id] = t.name_zh_cn || t.name_en || t.name || t.code || "";
    }
  }
  return map;
}

const source = {
  init: function () {
    return { ok: true };
  },

  /** 首页 = 每日收藏榜 */
  home: function (req) {
    return listMedia({ range: "timely" }, req);
  },

  /** 频道：cate 是榜单键（timely/weekly/monthly/all）或标签 code */
  category: function (req) {
    const cate = String(req.cate || "").trim();
    if (!cate) return emptyPage(req);
    if (RANGES[cate]) return listMedia({ range: cate, sort: req.sort || null }, req);
    return listMedia({ category: cate, sort: req.sort || null }, req);
  },

  /** 搜索 = 站点原生标签搜索（站点搜索框即 /search?tag=关键词），q 作为标签 code 过滤 */
  search: function (req) {
    const q = String(req.q || "").trim();
    if (!q) return { items: [], pagination: { page: 1, pages: 0, size: clampSize(req.size), total: 0 }, keyword: q };
    const page = listMedia({ category: q }, req);
    return { items: page.items, pagination: page.pagination, keyword: q };
  },

  /** 标签目录（单一分组，名称用站点中文本地化） */
  tags: function () {
    let list;
    try {
      list = apiGet("/api/tags", {});
    } catch (e) {
      throw new Error("HTTP 标签接口请求失败");
    }
    const tags = [];
    const seen = {};
    if (Array.isArray(list)) {
      for (let i = 0; i < list.length; i++) {
        const t = list[i];
        if (!t || !t.code || t.is_language || seen[t.code]) continue;
        seen[t.code] = 1;
        tags.push({
          id: t.id,
          name: t.name_zh_cn || t.name_en || t.name || t.code,
          slug: t.code,
        });
      }
    }
    return { categories: [{ name: "标签", tags: tags }] };
  },

  /** 搜索页标签提示（站点无热搜词，返回全部标签作建议） */
  hotTags: function () {
    let list;
    try {
      list = apiGet("/api/tags", {});
    } catch (e) {
      throw new Error("HTTP 标签接口请求失败");
    }
    const items = [];
    const seen = {};
    if (Array.isArray(list)) {
      for (let i = 0; i < list.length; i++) {
        const t = list[i];
        if (!t || !t.code || t.is_language || seen[t.code]) continue;
        seen[t.code] = 1;
        items.push({ name: t.name_zh_cn || t.name_en || t.name || t.code, slug: t.code });
      }
    }
    return { items: items };
  },

  /** 按标签浏览；tag 是 /api/tags 返回的 slug（标签 code） */
  tagVideos: function (req) {
    const tag = String(req.tag || "").trim();
    if (!tag) return emptyPage(req);
    return listMedia({ category: tag, sort: req.sort || null }, req);
  },

  /** 详情：ids 反查 -> url_cd 详情取新鲜直链与标签 */
  detail: function (req) {
    const id = req.id;
    const m = resolveById(id);
    const d = fetchFreshByUrlCd(m.url_cd) || m;
    const account = d.tweet_account || m.tweet_account || "";
    const cover = d.thumbnail || m.thumbnail || "";

    const tagIds = Array.isArray(d.tags) ? d.tags : [];
    let tagNames = [];
    if (tagIds.length > 0) {
      const map = tagNameMap();
      for (let i = 0; i < tagIds.length; i++) {
        const t = tagIds[i];
        const name = typeof t === "string" ? t : t && t.tag_id > 0 ? map[t.tag_id] : "";
        if (name) tagNames.push(name);
      }
    }

    return {
      id: id,
      title: titleOf(account, id),
      description:
        (account ? "来自 X 用户 @" + account + " 的视频。" : "") +
        (d.tweet_url ? "原推文：" + d.tweet_url : ""),
      cover: cover,
      tags: tagNames,
      score: 0,
      episode_count: 1,
      total_episodes: 1,
      episodes: [
        { ep_num: 1, title: titleOf(account, id), duration: toInt(d.time), status: 1 },
      ],
      counts: {
        collect: 0,
        comment: toInt(d.commentCount),
        hot: toInt(d.pv),
        like: toInt(d.favorite),
      },
      author: { id: id, name: account || "未知作者" },
      video_url: d.url || m.url || undefined,
      is_finished: true,
      is_original: 0,
      duration: toInt(d.time),
      created_at: d.posted_at || m.posted_at || undefined,
    };
  },

  /** 播放：始终经 ids 反查 + 详情接口取新鲜直链（列表旧链接可能 403/404） */
  playback: function (req) {
    const id = req.id;
    const m = resolveById(id);
    const d = fetchFreshByUrlCd(m.url_cd) || m;
    const url = d.url || m.url;
    if (!url) throw new Error("未能取得可播放的地址（ID：" + id + "）");
    const account = d.tweet_account || m.tweet_account || "";
    return {
      id: id,
      ep: req.ep || 1,
      title: titleOf(account, id),
      duration: toInt(d.time),
      video_url: url,
    };
  },
};

module.exports = source;
