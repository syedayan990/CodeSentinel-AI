import { useCallback, useEffect, useRef, useState } from 'react';

const BLOCKED = "Microphone access is blocked. Allow it in your browser's site settings.";
const MESSAGES = {
  'not-allowed': BLOCKED,
  'service-not-allowed': BLOCKED,
  'no-speech': "Didn't catch that. Try again.",
  network: 'Voice input needs an internet connection.',
};
const FALLBACK = 'Voice input stopped. Try again.';

const recognitionClass = () => window.SpeechRecognition || window.webkitSpeechRecognition;

/**
 * Browser speech recognition for one utterance at a time. `onResult(transcript)` gets the whole utterance heard so
 * far, so interim text is replaced on each call rather than appended. `stop()` still delivers the final result;
 * `abort()` drops anything that has not arrived yet.
 */
export function useSpeechInput({ lang = 'en-IN', onResult }) {
  const [supported] = useState(() => Boolean(recognitionClass()));
  const [listening, setListening] = useState(false);
  const [error, setError] = useState(null);
  const recognition = useRef(null);
  const latest = useRef(onResult);
  useEffect(() => {
    latest.current = onResult;
  });

  const abort = useCallback(() => {
    const r = recognition.current;
    if (!r) return;
    recognition.current = null;
    r.onresult = null;
    r.onerror = null;
    r.onend = null;
    r.abort();
    setListening(false);
  }, []);

  const stop = useCallback(() => recognition.current?.stop(), []);

  const start = useCallback(() => {
    const Recognition = recognitionClass();
    if (!Recognition || recognition.current) return;
    const r = new Recognition();
    r.lang = lang;
    r.continuous = false;
    r.interimResults = true;
    r.onresult = (event) => {
      const transcript = Array.from(event.results, (result) => result[0].transcript).join('');
      latest.current?.(transcript.trim());
    };
    r.onerror = (event) => setError(MESSAGES[event.error] ?? FALLBACK);
    r.onend = () => {
      recognition.current = null;
      setListening(false);
    };
    recognition.current = r;
    setError(null);
    try {
      r.start();
      setListening(true);
    } catch {
      recognition.current = null;
      setError(FALLBACK);
    }
  }, [lang]);

  const clearError = useCallback(() => setError(null), []);

  useEffect(() => abort, [abort]);

  return { supported, listening, error, start, stop, abort, clearError };
}
