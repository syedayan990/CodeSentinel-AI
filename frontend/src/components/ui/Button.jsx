import { forwardRef } from 'react';
import { LoaderCircle } from 'lucide-react';

const cx = (...parts) => parts.filter(Boolean).join(' ');

/**
 * variant: default | primary | approve | danger | ghost
 * size: sm | md | lg; `icon` renders a square icon-only button (pass aria-label).
 */
export const Button = forwardRef(function Button(
  { variant = 'default', size = 'md', icon = false, block = false, loading = false, className, children, disabled, type = 'button', ...rest },
  ref,
) {
  return (
    <button
      ref={ref}
      type={type}
      className={cx(
        'btn',
        variant !== 'default' && `btn--${variant}`,
        size !== 'md' && `btn--${size}`,
        icon && 'btn--icon',
        block && 'btn--block',
        className,
      )}
      disabled={disabled || loading}
      aria-busy={loading || undefined}
      {...rest}
    >
      {loading && <LoaderCircle size={14} className="spinner" aria-hidden="true" />}
      {children}
    </button>
  );
});

export { cx };
