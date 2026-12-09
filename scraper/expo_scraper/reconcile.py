"""與前次輸出對帳。使用者的追蹤掛在 id 上,id 一變追蹤就無聲斷掉,所以這裡的重點是「身分延續」:

1. 身分延續(依序套用,一個舊 id 只給一筆新資料):
   a. 前次已經把舊 id 沿用到別的 sourceId 上的(下面 b~d 的結果),依 sourceId 直接接回。
   b. moc 跨年續檔:長期展、常設展按年度重新登錄,12/31 截止,隔年 1/1 起換一個新 UID 續登。
      同核心標題(去年份)、同場館、「舊迄日 12/31、新起日次年 1/1~1/7」的視為同一檔:
      合併成一筆,沿用最早那筆的 id,起日取最早、迄日取最晚(這才是真正的閉展日)。
   c. twtc:sourceId 是站內 id,改名、改期都不變。舊資料的 id 是「展名+起日」雜湊,
      第一次遇到時用舊公式算出雜湊對回舊 id,之後靠 a 接回。
   d. 沒有穩定鍵的(twtc 沒有站內 id 的列、ff 改網址):標題相似 + 檔期相近 → 沿用舊 id。
2. 從來源消失的展覽標 removedAt 保留(app 提醒續用最後已知日期),不物理刪除。
   - 已閉展而被來源濾掉的不算下架(moc 會自己濾掉閉展的資料)。
   - 連續兩次沒抓到才標記:moc 時有時無,只缺一次就標「來源已移除」會一直誤報。
3. 保留期:閉展超過 30 天(本次抓到的也一樣,來源常殘留已結束的檔期),或消失超過 60 天,
   才真正移出檔案,控制檔案大小。
4. 讀前次輸出檔時逐筆容錯:舊檔是上一個版本的 schema,欄位改名或新增時若直接走 dataclass
   建構會整支爬蟲中斷。壞掉的單筆丟掉並印警告,不讓它拖垮整次抓取。
5. endDateProvisional:合併完才依最終日期計算(續檔接上後 12/31 就不再是閉展日)。
"""
from __future__ import annotations

import dataclasses
import logging
from datetime import date, timedelta

from .model import Exhibition
from .util import (core_title, dates_overlap, normalize_title, title_similarity, today_taipei,
                   twtc_legacy_id)

log = logging.getLogger(__name__)

SIM_THRESHOLD = 0.6
START_NEAR_DAYS = 45      # twtc:檔期沒重疊時,起日相差在此天數內仍視為同檔改期
KEEP_ENDED_DAYS = 30
KEEP_REMOVED_DAYS = 60
CONTINUATION_MAX_GAP_DAYS = 7   # moc 續檔:新檔最晚在次年 1/7 前開始
_DATE_ONLY_LEN = 10       # "YYYY-MM-DD"

_FIELDS = {f.name for f in dataclasses.fields(Exhibition)}


def _exhibition_from_prev(p: dict) -> Exhibition | None:
    """用前次輸出的 dict 重建 Exhibition。壞掉的一筆回 None(呼叫端丟掉它)。

    容忍三種舊檔:欄位改名的殘留、新增欄位缺漏、多出來的欄位。id 是必須的,
    沒 id 就沒身分可比對。
    """
    if not isinstance(p, dict) or not p.get("id"):
        return None
    unknown = set(p) - _FIELDS
    if unknown:
        log.warning("前次資料的 id=%s 含未知欄位 %s,已忽略", p.get("id"), sorted(unknown))
    known = {k: v for k, v in p.items() if k in _FIELDS}
    try:
        return Exhibition(**known)
    except TypeError as e:
        log.warning("前次資料的 id=%s 無法還原(%s),已丟棄該筆", p.get("id"), e)
        return None
    except Exception as e:                      # 缺必要欄位等
        log.warning("前次資料的 id=%s 解析失敗(%s),已丟棄該筆", p.get("id"), e)
        return None


def reconcile(
    fresh: list[Exhibition],
    prev: list[dict],
    fresh_sources: set[str],
    now_iso: str,
    prev_generated_at: str | None = None,
) -> list[Exhibition]:
    """fresh: 本次抓到的;prev: 上次輸出的 exhibitions;fresh_sources: 本次成功抓取的來源
    (失敗的來源整包沿用 prev,不做移除判定);prev_generated_at: 上次輸出的 generatedAt,
    用來判斷「上一次還在」(連續兩次缺席才標下架)。回傳合併後清單。

    prev 中無法還原的單筆會被丟棄並記警告 —— 舊檔壞掉時寧可少幾筆舊資料,
    也不要讓整個來源因此抓不到新資料。
    """
    today = today_taipei()

    # 先把壞掉的舊資料濾掉,後面的比對與沿用都只看能還原的
    prev = [p for p in (_exhibition_from_prev(p) for p in prev) if p is not None]
    fresh = [ex for ex in fresh if not _ended_long_ago(ex, today)]
    original_ids = [ex.id for ex in fresh]

    prev_ids = {p.id for p in prev}
    _restore_aliases(fresh, prev, prev_ids)
    fresh = _merge_moc_chains(fresh)
    _link_moc_continuations(fresh, prev, prev_ids)
    _reuse_twtc_legacy_ids(fresh, prev_ids)
    _reuse_by_similarity(fresh, prev, prev_ids, today)

    # 新資料改用了別的 id(沿用舊 id 或被併進續檔)→ 它原本的 id 不能再以「舊資料」身分出現
    final_ids = {ex.id for ex in fresh}
    absorbed = {i for i in original_ids if i not in final_ids}

    merged: dict[str, Exhibition] = {}
    for ex in fresh:
        ex.lastSeenAt = now_iso
        ex.removedAt = None
        if ex.id in merged:
            # 理論上不會發生(每個舊 id 只配一次);真的撞到時保留先出現的,不讓整次失敗
            log.warning("id=%s 重複出現,保留第一筆(%s)、略過(%s)", ex.id,
                        merged[ex.id].title, ex.title)
            continue
        merged[ex.id] = ex

    for old in prev:
        if old.id in merged or old.id in absorbed:
            continue
        if old.source in fresh_sources:
            # 本次有抓該來源但沒出現 → 可能從來源消失
            _mark_absent(old, today, now_iso, prev_generated_at)
        # 該來源本次失敗 → 原樣沿用(lastSeenAt / removedAt 不動)
        if _should_keep(old, today):
            merged[old.id] = old

    out = list(merged.values())
    for ex in out:
        ex.endDateProvisional = provisional_end(ex)
    return out


# ---------- 保留期 / 下架判定 ----------

def _ended_long_ago(ex: Exhibition, today: date) -> bool:
    try:
        return date.fromisoformat(ex.endDate) < today - timedelta(days=KEEP_ENDED_DAYS)
    except (ValueError, TypeError):
        return True


def _should_keep(ex: Exhibition, today: date) -> bool:
    if _ended_long_ago(ex, today):
        return False
    if ex.removedAt:
        removed_date = _parse_date(ex.removedAt)
        # removedAt 壞掉時無法判斷保留期,選擇保留(少刪勝過誤刪使用者的追蹤對象)
        if removed_date is not None and removed_date < today - timedelta(days=KEEP_REMOVED_DAYS):
            return False
    return True


def _mark_absent(old: Exhibition, today: date, now_iso: str, prev_generated_at: str | None) -> None:
    if old.removedAt is not None:
        return
    end = _parse_date(old.endDate)
    if end is not None and end < today:
        return  # 已閉展:被來源濾掉是正常的,不是下架
    if prev_generated_at and old.lastSeenAt == prev_generated_at:
        return  # 上一次還在:先觀察,連續兩次沒抓到才算下架
    old.removedAt = now_iso


def _parse_date(value) -> date | None:
    """只取日期部分解析。removedAt 可能是 "2026-08-01T08:00:00+08:00",也可能壞掉。"""
    if not isinstance(value, str) or len(value) < _DATE_ONLY_LEN:
        return None
    try:
        return date.fromisoformat(value[:_DATE_ONLY_LEN])
    except ValueError:
        return None


def provisional_end(ex: Exhibition) -> bool:
    """閉展日只是登錄期限:moc 的 12/31(年度登錄,203/274 筆都是),或常設展。"""
    if "常設" in (ex.title or ""):
        return True
    return ex.source == "moc" and (ex.endDate or "")[5:] == "12-31"


# ---------- 身分延續 ----------

def _restore_aliases(fresh: list[Exhibition], prev: list[Exhibition], prev_ids: set[str]) -> None:
    """a. 前次已沿用舊 id 的紀錄,id ≠ source:sourceId;新資料的 sourceId 對得上就接回那個 id。"""
    alias: dict[tuple[str, str], Exhibition] = {}
    for p in prev:
        if p.id != f"{p.source}:{p.sourceId}":
            alias.setdefault((p.source, p.sourceId), p)
    for ex in fresh:
        if ex.id in prev_ids:
            continue
        p = alias.get((ex.source, ex.sourceId))
        if p is None:
            continue
        ex.id = p.id
        if ex.source == "moc":
            # 合併過的續檔:前次那筆的起日是整串最早的開展日
            ex.startDate = min(ex.startDate, p.startDate)


def _moc_key(ex: Exhibition) -> tuple[str, str]:
    return core_title(ex.title), normalize_title(ex.venueName)


def _is_continuation(earlier: Exhibition, later: Exhibition) -> bool:
    """earlier 在 Y/12/31 截止,later 在 Y+1/1/1 ~ 1/7 開始。"""
    e_end, l_start = _parse_date(earlier.endDate), _parse_date(later.startDate)
    if e_end is None or l_start is None or (e_end.month, e_end.day) != (12, 31):
        return False
    return 1 <= (l_start - e_end).days <= CONTINUATION_MAX_GAP_DAYS


def _merge_moc_chains(fresh: list[Exhibition]) -> list[Exhibition]:
    """b(本次資料內):新舊兩年的登錄同時還在來源上 → 併成一筆。
    資料用最新那筆,id 用最早那筆(使用者追蹤的多半是它),起日最早、迄日最晚。"""
    groups: dict[tuple[str, str], list[Exhibition]] = {}
    for ex in fresh:
        if ex.source == "moc":
            groups.setdefault(_moc_key(ex), []).append(ex)
    drop: set[int] = set()
    for items in groups.values():
        if len(items) < 2:
            continue
        items.sort(key=lambda e: (e.startDate, e.endDate))
        head = items[0]
        for nxt in items[1:]:
            if nxt.id == head.id or _is_continuation(head, nxt):
                _absorb(head, nxt)
                drop.add(id(nxt))
            else:
                head = nxt
    return [ex for ex in fresh if id(ex) not in drop]


def _absorb(head: Exhibition, nxt: Exhibition) -> None:
    """把 nxt(較新的登錄)併進 head:保留 head 的 id 與起日,其餘欄位用 nxt 的。"""
    keep_id, keep_start = head.id, min(head.startDate, nxt.startDate)
    for f in dataclasses.fields(Exhibition):
        setattr(head, f.name, getattr(nxt, f.name))
    head.id = keep_id
    head.startDate = keep_start


def _link_moc_continuations(fresh: list[Exhibition], prev: list[Exhibition], prev_ids: set[str]) -> None:
    """b(對前次資料):舊登錄已經不在來源上(閉展被濾掉),新登錄才出現 → 接回舊 id。"""
    taken = {ex.id for ex in fresh}
    olds: dict[tuple[str, str], list[Exhibition]] = {}
    for p in prev:
        if p.source == "moc" and p.id not in taken:
            olds.setdefault(_moc_key(p), []).append(p)
    for ex in fresh:
        if ex.source != "moc" or ex.id in prev_ids:
            continue
        for p in olds.get(_moc_key(ex), []):
            if p.id not in taken and _is_continuation(p, ex):
                taken.add(p.id)
                ex.id = p.id
                ex.startDate = min(ex.startDate, p.startDate)
                break


def _reuse_twtc_legacy_ids(fresh: list[Exhibition], prev_ids: set[str]) -> None:
    """c. 改用站內 id 之前的資料:用舊公式算出雜湊 id,前次有這個 id 就沿用(sourceId 仍是站內 id)。"""
    taken = {ex.id for ex in fresh}
    for ex in fresh:
        if ex.source != "twtc" or ex.id in prev_ids:
            continue
        legacy = f"twtc:{twtc_legacy_id(ex.title, ex.startDate)}"
        if legacy != ex.id and legacy in prev_ids and legacy not in taken:
            taken.add(legacy)
            ex.id = legacy


def _reuse_by_similarity(fresh: list[Exhibition], prev: list[Exhibition], prev_ids: set[str],
                         today: date) -> None:
    """d. 後備:標題相似 + 檔期相近 → 沿用舊 id。
    twtc 允許改期(起日相差 45 天內);ff 只在檔期重疊時才認(它的系列活動名稱很像)。"""
    fresh_ids = {ex.id for ex in fresh}
    today_iso = today.isoformat()
    for source, allow_reschedule in (("twtc", True), ("ff", False)):
        # 候選:新資料裡沒有的舊 id,而且還沒結束 —— 已閉展的不可能「改名」成另一檔
        # (twtc 不再抓已過的季度,上一屆的同名展會大量出現在這裡)
        candidates = [p for p in prev if p.source == source and p.id not in fresh_ids
                      and p.endDate >= today_iso]
        unmatched_new = [ex for ex in fresh if ex.source == source and ex.id not in prev_ids]

        # 貪婪配對:全部組合算分,分數高的先配,一個舊 id 只給一個新展
        scored = []
        for ex in unmatched_new:
            for p in candidates:
                sim = title_similarity(ex.title, p.title)
                if sim < SIM_THRESHOLD:
                    continue
                if not _dates_near(ex, p, allow_reschedule):
                    continue
                scored.append((sim, ex, p))
        scored.sort(key=lambda t: -t[0])
        used_old, used_new = set(), set()
        for sim, ex, p in scored:
            if p.id in used_old or id(ex) in used_new:
                continue
            used_old.add(p.id)
            used_new.add(id(ex))
            ex.id = p.id   # sourceId 保留來源目前的鍵,下次由 _restore_aliases 直接接回


def _dates_near(ex: Exhibition, p: Exhibition, allow_reschedule: bool = True) -> bool:
    if dates_overlap(ex.startDate, ex.endDate, p.startDate, p.endDate):
        return True
    if not allow_reschedule:
        return False
    try:
        delta = abs((date.fromisoformat(ex.startDate) - date.fromisoformat(p.startDate)).days)
        return delta <= START_NEAR_DAYS
    except (TypeError, ValueError):
        return False
