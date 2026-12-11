import { getCopy } from "@/i18n";

const integer = new Intl.NumberFormat("zh-CN");

/** 33005 → "33,005". */
export function formatCount(value: number) {
  return integer.format(value);
}

/** 3200 → "3.2k"; values under 1000 stay as they are. */
export function formatCompact(value: number) {
  return value < 1000 ? String(value) : `${(value / 1000).toFixed(1)}k`;
}

/** Accepted share in [0, 1], or null when nothing has been submitted. */
export function acceptanceRate(accepted: number, submitted: number) {
  return submitted > 0 ? accepted / submitted : null;
}

/** 0.4773 → "47.7%"; null (nothing submitted) → "—". */
export function formatRate(rate: number | null) {
  return rate === null ? "—" : `${(rate * 100).toFixed(1)}%`;
}

/** 1000 → "1.00 s". */
export function formatSeconds(ms: number) {
  return `${(ms / 1000).toFixed(2)} s`;
}

/** 712 → "712 KB", 33116 → "32.3 MB". */
export function formatMemory(kb: number) {
  return kb < 1024 ? `${kb} KB` : `${(kb / 1024).toFixed(1)} MB`;
}

/** Server timestamps carry no zone suffix and are in UTC+8. */
export function parseServerTime(time: string) {
  return new Date(`${time}+08:00`);
}

const pad = (value: number) => String(value).padStart(2, "0");

/** "2026-11-01 21:16" in the viewer's time zone. */
export function formatDateTime(time: string) {
  const date = parseServerTime(time);
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function startOfDay(date: Date) {
  const day = new Date(date);
  day.setHours(0, 0, 0, 0);
  return day;
}

/**
 * "刚刚", "12 分钟前", "3 小时前", "昨天 21:14", "10-26 09:41", then "2025-10-26"
 * for earlier years. Calendar days are the viewer's own.
 */
export function formatRelativeTime(time: string, now = new Date()) {
  const copy = getCopy().time;
  const date = parseServerTime(time);
  const minutes = Math.floor((now.getTime() - date.getTime()) / 60_000);
  if (minutes < 1) return copy.justNow;
  if (minutes < 60) return copy.minutesAgo(minutes);

  const clock = `${pad(date.getHours())}:${pad(date.getMinutes())}`;
  // Rounded because a day across a DST change isn't 24 hours.
  const days = Math.round(
    (startOfDay(now).getTime() - startOfDay(date).getTime()) / 86_400_000,
  );
  if (days === 0) return copy.hoursAgo(Math.floor(minutes / 60));
  if (days === 1) return copy.yesterday(clock);

  const monthDay = `${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
  if (date.getFullYear() === now.getFullYear()) return `${monthDay} ${clock}`;
  return `${date.getFullYear()}-${monthDay}`;
}
