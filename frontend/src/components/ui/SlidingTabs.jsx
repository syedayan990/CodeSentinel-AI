import { useLayoutEffect, useRef, useState } from 'react';

/** Measures the active child so a single indicator can glide between options. */
function useIndicator(activeKey, deps = []) {
  const container = useRef(null);
  const [box, setBox] = useState(null);

  useLayoutEffect(() => {
    const measure = () => {
      const el = container.current?.querySelector('[data-active="true"]');
      if (el) setBox({ left: el.offsetLeft, width: el.offsetWidth });
    };
    measure();
    const observer = new ResizeObserver(measure);
    if (container.current) observer.observe(container.current);
    return () => observer.disconnect();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeKey, ...deps]);

  return [container, box];
}

/** Underlined tabs (role=tablist). items: [{ key, label, icon?, count? }] */
export function Tabs({ items, value, onChange, label }) {
  const [ref, box] = useIndicator(value);

  const onKeyDown = (event) => {
    const i = items.findIndex((t) => t.key === value);
    if (event.key === 'ArrowRight') onChange(items[(i + 1) % items.length].key);
    if (event.key === 'ArrowLeft') onChange(items[(i - 1 + items.length) % items.length].key);
  };

  return (
    <div ref={ref} className="tabs" role="tablist" aria-label={label} onKeyDown={onKeyDown}>
      {items.map(({ key, label: text, icon: Icon, count }) => (
        <button
          key={key}
          type="button"
          role="tab"
          className="tab"
          aria-selected={key === value}
          tabIndex={key === value ? 0 : -1}
          data-active={key === value}
          onClick={() => onChange(key)}
        >
          {Icon && <Icon size={15} />}
          {text}
          {count != null && <span className="badge">{count}</span>}
        </button>
      ))}
      {box && <span className="tab-ink" style={{ width: box.width, transform: `translateX(${box.left}px)` }} />}
    </div>
  );
}

/** Compact pill switcher for filters. options: [{ value, label }] */
export function Segmented({ options, value, onChange, label }) {
  const [ref, box] = useIndicator(value);
  return (
    <div ref={ref} className="segmented" role="group" aria-label={label}>
      {box && <span className="segmented-thumb" style={{ width: box.width, transform: `translateX(${box.left - 3}px)`, left: 3 }} />}
      {options.map((o) => (
        <button key={o.value} type="button" aria-pressed={o.value === value} data-active={o.value === value} onClick={() => onChange(o.value)}>
          {o.label}
        </button>
      ))}
    </div>
  );
}
