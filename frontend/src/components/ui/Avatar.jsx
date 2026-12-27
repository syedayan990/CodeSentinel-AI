import { useState } from 'react';
import { CircleAlert } from 'lucide-react';

function initials(name, login) {
  const source = (name || login || '?').trim();
  const words = source.split(/\s+/).filter(Boolean);
  return (words.length > 1 ? words[0][0] + words[words.length - 1][0] : source.slice(0, 2)).toUpperCase();
}

/** GitHub avatar with an initials fallback when there is no image or it fails to load. */
export function Avatar({ src, name, login, size = 30, demo = false, error = false }) {
  const [broken, setBroken] = useState(false);
  const style = { width: size, height: size, fontSize: Math.round(size * 0.38) };

  if (error) {
    return (
      <span className="avatar" style={{ ...style, color: 'var(--warn)' }} aria-hidden="true">
        <CircleAlert size={Math.round(size * 0.55)} />
      </span>
    );
  }

  return (
    <span className={`avatar${demo ? ' avatar--demo' : ''}`} style={style} aria-hidden="true">
      {src && !broken ? <img src={src} alt="" referrerPolicy="no-referrer" onError={() => setBroken(true)} /> : demo ? 'D' : initials(name, login)}
    </span>
  );
}
