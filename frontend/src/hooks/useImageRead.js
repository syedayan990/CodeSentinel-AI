import { useCallback, useEffect, useRef, useState } from 'react';

/** Sent when the box is empty and an image is ready. */
export const DEFAULT_IMAGE_QUESTION = 'Explain this image and show where it is in the code.';

const MAX_BYTES = 4 * 1024 * 1024; // the server refuses more (ImageValidator)
const TYPES = ['image/png', 'image/jpeg'];

const WRONG_TYPE = "This file can't be read as an image. Use a PNG or JPEG image.";
const TOO_LARGE = 'The image is larger than 4 MB. Use a smaller image.';
const NOTHING_FOUND = 'No text or details were found in this image.';
const FAILED = "The image couldn't be read. Try again.";

// A data: URL, because the page's Content-Security-Policy allows data: images but not blob: ones.
function dataUrl(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
}

/**
 * Reads one image with `read(file, {signal})` and keeps its text, which is sent with the question as separate
 * context. A newer image, remove() or unmounting cancels the request, and its late answer is ignored.
 */
export function useImageRead({ read }) {
  const [image, setImage] = useState(null);
  const [reading, setReading] = useState(false);
  const [text, setText] = useState(null);
  const [error, setError] = useState(null);
  const request = useRef(null);
  const shown = useRef(0); // which image the chip shows, so a late preview of a removed one is dropped

  const cancel = useCallback(() => {
    request.current?.abort();
    request.current = null;
  }, []);

  const remove = useCallback(() => {
    cancel();
    shown.current += 1;
    setImage(null);
    setReading(false);
    setText(null);
  }, [cancel]);

  const choose = useCallback(
    (file) => {
      if (!file || !read) return;
      remove();
      setError(null);
      if (!TYPES.includes(file.type)) {
        setError(WRONG_TYPE);
        return;
      }
      if (file.size > MAX_BYTES) {
        setError(TOO_LARGE);
        return;
      }
      const controller = new AbortController();
      request.current = controller;
      const current = () => request.current === controller;
      const id = shown.current;
      setImage({ name: file.name || 'Pasted image', preview: null });
      setReading(true);
      dataUrl(file)
        .then((preview) => shown.current === id && setImage((chip) => chip && { ...chip, preview }))
        .catch(() => {});
      read(file, { signal: controller.signal })
        .then((result) => {
          if (!current()) return;
          const found = typeof result?.text === 'string' ? result.text.trim() : '';
          if (found) {
            setText(found);
          } else {
            remove();
            setError(NOTHING_FOUND);
          }
        })
        .catch((e) => {
          if (!current() || e?.name === 'AbortError') return;
          remove();
          setError(e?.message || FAILED);
        })
        .finally(() => {
          if (current()) {
            request.current = null;
            setReading(false);
          }
        });
    },
    [read, remove],
  );

  const clearError = useCallback(() => setError(null), []);

  useEffect(() => cancel, [cancel]);

  return { image, reading, text, error, choose, remove, clearError };
}
