import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { Composer } from '../Composer';
import { PreferencesProvider } from '../../../context/PreferencesContext';

// Stands in for Chrome's webkitSpeechRecognition; the test drives its events.
class FakeRecognition {
  static instances = [];

  constructor() {
    this.calls = [];
    FakeRecognition.instances.push(this);
  }

  start() {
    this.calls.push('start');
  }

  stop() {
    this.calls.push('stop');
  }

  abort() {
    this.calls.push('abort');
  }

  say(transcript, isFinal = false) {
    const result = Object.assign([{ transcript }], { isFinal });
    act(() => this.onresult?.({ resultIndex: 0, results: [result] }));
  }

  fail(code) {
    act(() => {
      this.onerror?.({ error: code });
      this.onend?.();
    });
  }

  end() {
    act(() => this.onend?.());
  }
}

const recognition = () => FakeRecognition.instances.at(-1);
const box = () => screen.getByRole('textbox', { name: /ask about this repository/i });
const mic = () => screen.getByRole('button', { name: /voice input/i });

function renderComposer(props = {}) {
  const sent = [];
  const utils = render(<Composer onSend={(q) => sent.push(q)} {...props} />);
  return { sent, ...utils };
}

beforeEach(() => {
  FakeRecognition.instances = [];
  window.webkitSpeechRecognition = FakeRecognition;
});

afterEach(() => {
  delete window.webkitSpeechRecognition;
});

describe('Composer voice input', () => {
  it('hides the microphone button when the browser has no speech recognition', () => {
    delete window.webkitSpeechRecognition;
    renderComposer();
    expect(screen.queryByRole('button', { name: /voice input/i })).not.toBeInTheDocument();
  });

  it('listens for one utterance in English (India) and tells screen readers', () => {
    renderComposer();
    expect(mic()).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByRole('status')).toHaveTextContent('');

    fireEvent.click(mic());
    expect(recognition()).toMatchObject({ lang: 'en-IN', continuous: false, interimResults: true, calls: ['start'] });
    expect(mic()).toHaveAccessibleName('Stop voice input');
    expect(mic()).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('status')).toHaveTextContent('Listening…');
    expect(box()).toHaveAttribute('readonly');
    expect(box()).toBeEnabled();
  });

  it('uses the language chosen in Settings', () => {
    localStorage.setItem('codesentinel.preferences', JSON.stringify({ voiceLang: 'hi-IN' }));
    render(
      <PreferencesProvider>
        <Composer onSend={() => {}} />
      </PreferencesProvider>,
    );
    fireEvent.click(mic());
    expect(recognition().lang).toBe('hi-IN');
  });

  it('shows interim text, then appends the final text after a single space, and does not send it', () => {
    const { sent } = renderComposer();
    fireEvent.change(box(), { target: { value: 'Where is ' } });
    fireEvent.click(mic());

    recognition().say('the login');
    expect(box()).toHaveValue('Where is the login');
    recognition().say('the login controller', true);
    recognition().end();

    expect(box()).toHaveValue('Where is the login controller');
    expect(box()).not.toHaveAttribute('readonly');
    expect(mic()).toHaveAccessibleName('Start voice input');
    expect(sent).toEqual([]);
  });

  it('never fills the box past 2,000 characters', () => {
    renderComposer();
    fireEvent.change(box(), { target: { value: 'x'.repeat(1995) } });
    fireEvent.click(mic());
    recognition().say('hello world', true);
    expect(box().value).toHaveLength(2000);
  });

  it('stops on Esc, keeping the final words', () => {
    renderComposer();
    fireEvent.click(mic());
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(recognition().calls).toEqual(['start', 'stop']);
    recognition().say('route config', true);
    recognition().end();
    expect(box()).toHaveValue('route config');
  });

  it('aborts when Send is clicked while listening, and ignores results that arrive later', () => {
    const { sent } = renderComposer();
    fireEvent.change(box(), { target: { value: 'Where is the router?' } });
    fireEvent.click(mic());
    fireEvent.click(screen.getByRole('button', { name: 'Send question' }));

    expect(recognition().calls).toEqual(['start', 'abort']);
    expect(sent).toEqual(['Where is the router?']);
    recognition().say('late words', true);
    expect(box()).toHaveValue('');
    expect(screen.getByRole('status')).toHaveTextContent('');
  });

  it('explains a blocked microphone and clears the message on the next action', () => {
    renderComposer();
    fireEvent.click(mic());
    recognition().fail('not-allowed');
    expect(screen.getByText("Microphone access is blocked. Allow it in your browser's site settings.")).toBeInTheDocument();
    expect(mic()).toHaveAccessibleName('Start voice input');

    fireEvent.change(box(), { target: { value: 'typed instead' } });
    expect(screen.queryByText(/microphone access is blocked/i)).not.toBeInTheDocument();

    fireEvent.click(mic());
    recognition().fail('audio-capture');
    expect(screen.getByText('Voice input stopped. Try again.')).toBeInTheDocument();
  });

  it('is disabled while the box is disabled or busy, and stops listening when that happens', () => {
    const { rerender } = renderComposer();
    fireEvent.click(mic());
    rerender(<Composer onSend={() => {}} busy />);
    expect(recognition().calls).toEqual(['start', 'abort']);
    expect(mic()).toBeDisabled();
    expect(mic()).toHaveAttribute('aria-pressed', 'false');

    rerender(<Composer onSend={() => {}} disabled disabledReason="Index this repository first" />);
    expect(mic()).toBeDisabled();
  });

  it('releases the microphone when the composer unmounts', () => {
    const { unmount } = renderComposer();
    fireEvent.click(mic());
    unmount();
    expect(recognition().calls).toEqual(['start', 'abort']);
  });
});
