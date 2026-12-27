// Demo timestamps are generated relative to page load so the prototype never looks stale.
const now = Date.now();
const MIN = 60_000;
const HOUR = 60 * MIN;
const DAY = 24 * HOUR;

export const ago = {
  minutes: (n) => new Date(now - n * MIN).toISOString(),
  hours: (n) => new Date(now - n * HOUR).toISOString(),
  days: (n) => new Date(now - n * DAY).toISOString(),
};

export const ahead = {
  hours: (n) => new Date(now + n * HOUR).toISOString(),
  minutes: (n) => new Date(now + n * MIN).toISOString(),
};
