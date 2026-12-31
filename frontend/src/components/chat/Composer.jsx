import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { ArrowUp, Mic, Square } from 'lucide-react';
import { Button } from '../ui/Button';
import { Tooltip } from '../ui/Tooltip';
import { modKKey, useHotkey } from '../../hooks/useHotkey';
import { useSpeechInput } from '../../hooks/useSpeechInput';
import { usePreferences } from '../../context/PreferencesContext';

const MIN = 3; // ChatRequest: @Size(min = 3, max = 2000)
const MAX = 2000;
const COUNTER_FROM = 1800; // the character counter appears only above this length

const escapeKey = (e) => e.key === 'Escape';

function appendSpoken(current, spoken) {
  if (!spoken) return current;
  const head = current.trimEnd();
  return (head ? `${head} ${spoken}` : spoken).slice(0, MAX);
}

export function Composer({ onSend, disabled, disabledReason, busy }) {
  const [text, setText] = useState('');
  const area = useRef(null);
  const beforeSpeech = useRef('');
  const lang = usePreferences()?.prefs.voiceLang ?? 'en-IN';
  const { supported, listening, error, start, stop, abort, clearError } = useSpeechInput({
    lang,
    onResult: (spoken) => setText(appendSpoken(beforeSpeech.current, spoken)),
  });
  const trimmed = text.trim();
  const tooShort = trimmed.length > 0 && trimmed.length < MIN;
  const canSend = !disabled && !busy && trimmed.length >= MIN && trimmed.length <= MAX;

  useHotkey(escapeKey, () => stop(), { enabled: listening });

  useEffect(() => {
    if (disabled || busy) abort();
  }, [disabled, busy, abort]);

  // Ctrl+K (Cmd+K on macOS) puts the cursor in the question box from anywhere on the chat page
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
    // abort, not stop: a final result arriving after this would refill the box just cleared
    abort();
    clearError();
    onSend(trimmed);
    setText('');
  };

  const toggleVoice = () => {
    if (listening) {
      stop();
      return;
    }
    beforeSpeech.current = text;
    start();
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
          readOnly={listening}
          aria-keyshortcuts="Control+K Meta+K"
          placeholder={disabled ? disabledReason : 'Ask how something works, where it lives or why it fails'}
          onChange={(e) => {
            clearError();
            setText(e.target.value);
          }}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              submit();
            }
          }}
        />
        <div className="composer-foot">
          {/* No keyboard-hint line; Enter, Shift+Enter and Ctrl/Cmd+K still work (see aria-keyshortcuts) */}
          {error ? (
            <span className="composer-note">{error}</span>
          ) : (
            tooShort && <span className="composer-note">Questions need at least 3 characters.</span>
          )}
          {/* Always rendered so screen readers announce the change */}
          <span role="status" className={listening ? 'composer-listening' : 'sr-only'}>
            {listening ? 'Listening…' : ''}
          </span>
          <span className="composer-count ml-auto tabular" aria-live="polite">
            {text.length > COUNTER_FROM ? `${text.length.toLocaleString('en-US')} of ${MAX.toLocaleString('en-US')}` : ''}
          </span>
          {supported && (
            <Tooltip label={listening ? 'Stop (Esc)' : 'Voice input'} side="top">
              <Button
                variant="ghost"
                size="sm"
                icon
                className="composer-mic"
                disabled={disabled || busy}
                aria-label={listening ? 'Stop voice input' : 'Start voice input'}
                aria-pressed={listening}
                onClick={toggleVoice}
              >
                {listening ? <Square size={13} /> : <Mic size={15} />}
              </Button>
            </Tooltip>
          )}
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
