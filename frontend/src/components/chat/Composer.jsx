import { useLayoutEffect, useRef, useState } from 'react';
import { ArrowUp } from 'lucide-react';
import { Button } from '../ui/Button';

const MIN = 3; // ChatRequest: @Size(min = 3, max = 2000)
const MAX = 2000;

export function Composer({ onSend, disabled, disabledReason, busy }) {
  const [text, setText] = useState('');
  const area = useRef(null);
  const trimmed = text.trim();
  const tooShort = trimmed.length > 0 && trimmed.length < MIN;
  const canSend = !disabled && !busy && trimmed.length >= MIN && trimmed.length <= MAX;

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
          placeholder={disabled ? disabledReason : 'Ask about this codebase: how something works, where it lives, why it fails'}
          onChange={(e) => setText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              submit();
            }
          }}
        />
        <div className="composer-foot">
          <span>
            {tooShort ? (
              'Questions need at least 3 characters.'
            ) : (
              <>
                <kbd>Enter</kbd> to send, <kbd>Shift</kbd>+<kbd>Enter</kbd> for a new line
              </>
            )}
          </span>
          <span className="ml-auto mono tabular" aria-live="polite">
            {text.length > MAX * 0.8 ? `${text.length}/${MAX}` : ''}
          </span>
          <Button type="submit" variant="primary" size="sm" icon disabled={!canSend} aria-label="Send question">
            <ArrowUp size={15} />
          </Button>
        </div>
      </form>
    </div>
  );
}
