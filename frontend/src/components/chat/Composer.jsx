import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { ArrowUp, ImagePlus, Mic, Square, X } from 'lucide-react';
import { Button } from '../ui/Button';
import { Tooltip } from '../ui/Tooltip';
import { modKKey, useHotkey } from '../../hooks/useHotkey';
import { useSpeechInput } from '../../hooks/useSpeechInput';
import { DEFAULT_IMAGE_QUESTION, useImageRead } from '../../hooks/useImageRead';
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

const hasFiles = (e) => Array.from(e.dataTransfer?.types ?? []).includes('Files');

/**
 * `onReadImage(file, {signal})` is given only when the server reads images; otherwise there is no attach button.
 * `onSend(question, attachment)`: attachment is {imageText, image: {name, preview}} when an image was read.
 */
export function Composer({ onSend, disabled, disabledReason, busy, onReadImage }) {
  const [text, setText] = useState('');
  const [dragging, setDragging] = useState(false);
  const [triedSend, setTriedSend] = useState(false);
  const [showImageText, setShowImageText] = useState(false);
  const imageTextId = useId();
  const area = useRef(null);
  const picker = useRef(null);
  const beforeSpeech = useRef('');
  const lang = usePreferences()?.prefs.voiceLang ?? 'en-IN';
  const { supported, listening, error, start, stop, abort, clearError } = useSpeechInput({
    lang,
    onResult: (spoken) => setText(appendSpoken(beforeSpeech.current, spoken)),
  });
  const imageRead = useImageRead({ read: onReadImage });
  const { reading } = imageRead;
  const imageReady = Boolean(imageRead.text);
  const trimmed = text.trim();
  const tooShort = trimmed.length > 0 && trimmed.length < MIN;
  // An image that is ready may be sent with an empty box (DEFAULT_IMAGE_QUESTION). Not while an image is read:
  // its text has to go with the question, and only Remove image cancels the read.
  const canSend = !disabled && !busy && !reading
    && ((trimmed.length >= MIN && trimmed.length <= MAX) || (imageReady && trimmed.length === 0));
  const canAttach = Boolean(onReadImage) && !disabled && !busy && !reading;
  const note = error || imageRead.error || (triedSend && reading ? 'Wait for the image to be read, then send.' : null);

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
    if (reading) {
      setTriedSend(true);
      return;
    }
    if (!canSend) return;
    // abort, not stop: a final result arriving after this would refill the box just cleared
    abort();
    clearError();
    const attachment = imageReady
      ? { imageText: imageRead.text, image: { name: imageRead.image.name, preview: imageRead.image.preview } }
      : undefined;
    imageRead.remove();
    imageRead.clearError();
    setShowImageText(false);
    onSend(trimmed || DEFAULT_IMAGE_QUESTION, attachment);
    setText('');
  };

  const attach = (file) => {
    if (!canAttach || !file) return;
    clearError();
    setTriedSend(false);
    setShowImageText(false);
    imageRead.choose(file);
  };

  const onPaste = (e) => {
    const item = Array.from(e.clipboardData?.items ?? []).find((i) => i.kind === 'file' && i.type.startsWith('image/'));
    if (!item || !canAttach) return;
    e.preventDefault();
    attach(item.getAsFile());
  };

  const toggleVoice = () => {
    if (listening) {
      stop();
      return;
    }
    beforeSpeech.current = text;
    imageRead.clearError();
    start();
  };

  return (
    <div className="composer-wrap">
      <form
        className={dragging ? 'composer is-dragging' : 'composer'}
        onSubmit={(e) => {
          e.preventDefault();
          submit();
        }}
        onDragOver={(e) => {
          if (!canAttach || !hasFiles(e)) return;
          e.preventDefault();
          setDragging(true);
        }}
        onDragLeave={() => setDragging(false)}
        onDrop={(e) => {
          setDragging(false);
          if (!canAttach || !hasFiles(e)) return;
          e.preventDefault();
          attach(e.dataTransfer.files[0]);
        }}
      >
        <label htmlFor="chat-question" className="sr-only">
          Ask about this repository
        </label>
        {imageRead.image && (
          <div className="composer-image-wrap">
            <div className="composer-image">
              {imageRead.image.preview ? (
                <img src={imageRead.image.preview} alt="" />
              ) : (
                <span className="composer-image-thumb" />
              )}
              <span className="composer-image-label">
                <span className="composer-image-name">{imageRead.image.name}</span>
                <span className="composer-image-state">{reading ? 'Reading image…' : 'Image ready'}</span>
              </span>
              {imageReady && (
                <Button
                  variant="ghost"
                  size="sm"
                  aria-expanded={showImageText}
                  aria-controls={imageTextId}
                  onClick={() => setShowImageText((shown) => !shown)}
                >
                  {showImageText ? 'Hide text' : 'View text'}
                </Button>
              )}
              <Tooltip label="Remove image" side="top">
                <Button
                  variant="ghost"
                  size="sm"
                  icon
                  aria-label="Remove image"
                  onClick={() => {
                    setShowImageText(false);
                    imageRead.remove();
                  }}
                >
                  <X size={13} />
                </Button>
              </Tooltip>
            </div>
            {imageReady && showImageText && (
              // Focusable so the text can be scrolled with the keyboard
              <pre id={imageTextId} className="composer-image-text" tabIndex={0} aria-label="Text read from the image">
                {imageRead.text}
              </pre>
            )}
          </div>
        )}
        <textarea
          id="chat-question"
          ref={area}
          rows={1}
          value={text}
          maxLength={MAX}
          disabled={disabled}
          readOnly={listening}
          aria-keyshortcuts="Control+K Meta+K"
          placeholder={
            disabled
              ? disabledReason
              : imageReady
                ? 'Ask about this image'
                : 'Ask how something works, where it lives or why it fails'
          }
          onChange={(e) => {
            clearError();
            imageRead.clearError();
            setText(e.target.value);
          }}
          onPaste={onPaste}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              submit();
            }
          }}
        />
        <div className="composer-foot">
          {/* No keyboard-hint line; Enter, Shift+Enter and Ctrl/Cmd+K still work (see aria-keyshortcuts) */}
          {note ? (
            <span className="composer-note">{note}</span>
          ) : (
            tooShort && <span className="composer-note">Questions need at least 3 characters.</span>
          )}
          {/* Always rendered so screen readers announce the change */}
          <span role="status" className={listening || reading ? 'composer-listening' : 'sr-only'}>
            {listening && 'Listening…'}
            {reading && 'Reading image…'}
            {!listening && !reading && imageReady && 'Image ready. Ask your question and send.'}
          </span>
          <span className="composer-count ml-auto tabular" aria-live="polite">
            {text.length > COUNTER_FROM ? `${text.length.toLocaleString('en-US')} of ${MAX.toLocaleString('en-US')}` : ''}
          </span>
          {onReadImage && (
            <>
              <input
                ref={picker}
                type="file"
                accept="image/png,image/jpeg"
                className="sr-only"
                tabIndex={-1}
                aria-hidden="true"
                onChange={(e) => {
                  attach(e.target.files?.[0]);
                  e.target.value = '';
                }}
              />
              <Tooltip label="Attach an image" side="top">
                <Button
                  variant="ghost"
                  size="sm"
                  icon
                  disabled={!canAttach}
                  aria-label="Attach an image"
                  onClick={() => picker.current?.click()}
                >
                  <ImagePlus size={15} />
                </Button>
              </Tooltip>
            </>
          )}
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
