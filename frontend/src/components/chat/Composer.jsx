import { useLayoutEffect, useRef, useState } from 'react';
import { ArrowUp } from 'lucide-react';
import { Button } from '../ui/Button';
import { Tooltip } from '../ui/Tooltip';
import { modKKey, useHotkey } from '../../hooks/useHotkey';

const MIN = 3; // ChatRequest: @Size(min = 3, max = 2000)
const MAX = 2000;
const COUNTER_FROM = 1800; // the character counter appears only above this length

export function Composer({ onSend, disabled, disabledReason, busy }) {
  const [text, setText] = useState('');
  const area = useRef(null);
  const trimmed = text.trim();
  const tooShort = trimmed.length > 0 && trimmed.length < MIN;
  const canSend = !disabled && !busy && trimmed.length >= MIN && trimmed.length <= MAX;

  // Phase M: Ctrl+K (Cmd+K on macOS) puts the cursor in the question box from anywhere on the chat page
  useHotkey(modKKey, (event) => {
    if (!area.current || area.current.disabled) return;
    event.preventDefault();
    area.current.focus();
  });

  // Grow with the content up to the CSS max-height.
  useLayoutEffect(() => {
    const el = area.current;
    if (!el) return;
    el.style.height = 'auto';
    el.style.height = `${el.scrollHeight}px`;
  }, [text]);

  const submit = () => {
    if (!canSend) return;
    onSend(trimmed);
    setText('');
  };

  return (
    <div className="composer-wrap">
      <form
        className="composer"
        onSubmit={(e) => {
          e.preventDefault();
          submit();
        }}
      >
        <label htmlFor="chat-question" className="sr-only">
          Ask about this repository
        </label>
        <textarea
          id="chat-question"
          ref={area}
          rows={1}
          value={text}
          maxLength={MAX}
          disabled={disabled}
          aria-keyshortcuts="Control+K Meta+K"
          placeholder={disabled ? disabledReason : 'Ask how something works, where it lives or why it fails'}
          onChange={(e) => setText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              submit();
            }
          }}
        />
        <div className="composer-foot">
          {/* Phase M: no keyboard-hint line; Enter, Shift+Enter and Ctrl/Cmd+K still work (see aria-keyshortcuts) */}
          {tooShort && <span className="composer-note">Questions need at least 3 characters.</span>}
          <span className="composer-count ml-auto tabular" aria-live="polite">
            {text.length > COUNTER_FROM ? `${text.length.toLocaleString('en-US')} of ${MAX.toLocaleString('en-US')}` : ''}
          </span>
          <Tooltip label="Send (Enter)" side="top">
            <Button type="submit" variant="primary" size="sm" icon disabled={!canSend} aria-label="Send question">
              <ArrowUp size={15} />
            </Button>
          </Tooltip>
        </div>
      </form>
    </div>
  );
}
