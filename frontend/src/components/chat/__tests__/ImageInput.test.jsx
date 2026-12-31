import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { Composer } from '../Composer';
import { server } from '../../../test/server';
import { repo } from '../../../test/fixtures';
import { frame, sseResponse } from '../../../test/sse';
import { signIn } from '../../../test/renderApp';
import { resetImageInputInfo } from '../../../lib/imageInputInfo';
import { DEFAULT_IMAGE_QUESTION } from '../../../hooks/useImageRead';

const png = (name = 'stack-trace.png', size = 1000) => new File([new Uint8Array(size)], name, { type: 'image/png' });
const READ_TEXT = 'Text in image:\nNullPointerException at OwnerController.java:42';

// A read the test finishes by hand, so the "reading" state can be checked first.
function pendingRead() {
  const calls = [];
  const read = (file, { signal }) =>
    new Promise((resolve, reject) => {
      calls.push({ file, signal, resolve, reject });
    });
  return { read, calls };
}

const box = () => screen.getByRole('textbox', { name: /ask about this repository/i });
const attachButton = () => screen.getByRole('button', { name: 'Attach an image' });
const sendButton = () => screen.getByRole('button', { name: 'Send question' });
const picker = (root) => root.querySelector('input[type="file"]');

const stored = () => Array.from({ length: sessionStorage.length }, (_, i) => sessionStorage.getItem(sessionStorage.key(i))).join('');

function renderComposer(read) {
  const sent = [];
  const onSend = (question, attachment) => sent.push({ question, attachment });
  const utils = render(<Composer onSend={onSend} onReadImage={read} />);
  return { sent, ...utils };
}

async function readyImage(calls, container) {
  fireEvent.change(picker(container), { target: { files: [png()] } });
  await act(async () => calls[0].resolve({ text: READ_TEXT }));
}

afterEach(() => {
  delete window.webkitSpeechRecognition;
  resetImageInputInfo();
});

describe('Composer image input', () => {
  it('has no attach button unless the server reads images', () => {
    render(<Composer onSend={() => {}} />);
    expect(screen.queryByRole('button', { name: 'Attach an image' })).not.toBeInTheDocument();
  });

  it('reads the image into the chip, never into the question box, and shows the text on request', async () => {
    const { read, calls } = pendingRead();
    const { container } = renderComposer(read);
    fireEvent.change(picker(container), { target: { files: [png()] } });

    expect(screen.getByRole('status')).toHaveTextContent('Reading image…');
    expect(screen.getByText('stack-trace.png')).toBeInTheDocument();
    expect(sendButton()).toBeDisabled();
    expect(attachButton()).toBeDisabled();

    await act(async () => calls[0].resolve({ text: READ_TEXT }));
    expect(attachButton()).toBeEnabled();
    expect(box()).toHaveValue('');
    expect(box()).toHaveAttribute('placeholder', 'Ask about this image');
    expect(screen.getByText('Image ready')).toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('Image ready. Ask your question and send.');

    const view = screen.getByRole('button', { name: 'View text' });
    expect(view).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(view);
    const shown = screen.getByLabelText('Text read from the image');
    expect(shown).toHaveTextContent('NullPointerException at OwnerController.java:42');
    expect(shown).toHaveAttribute('tabindex', '0');
    expect(screen.getByRole('button', { name: 'Hide text' })).toHaveAttribute('aria-expanded', 'true');
    await waitFor(() => {
      const preview = container.querySelector('.composer-image img');
      expect(preview).toHaveAttribute('src', expect.stringMatching(/^data:image\/png;/));
    });
  });

  it('sends the typed question with the image text as a separate attachment, then clears the image', async () => {
    const { read, calls } = pendingRead();
    const { container, sent } = renderComposer(read);
    await readyImage(calls, container);

    fireEvent.change(box(), { target: { value: 'why does this fail?' } });
    fireEvent.keyDown(box(), { key: 'Enter' });

    expect(sent).toHaveLength(1);
    expect(sent[0].question).toBe('why does this fail?');
    expect(sent[0].attachment.imageText).toBe(READ_TEXT);
    expect(sent[0].attachment.image.name).toBe('stack-trace.png');
    expect(screen.queryByText('stack-trace.png')).not.toBeInTheDocument();
    expect(box()).toHaveValue('');
  });

  it('sends the default question when the box is empty and an image is ready', async () => {
    const { read, calls } = pendingRead();
    const { container, sent } = renderComposer(read);
    await readyImage(calls, container);

    fireEvent.click(sendButton());
    expect(sent[0].question).toBe(DEFAULT_IMAGE_QUESTION);
    expect(sent[0].attachment.imageText).toBe(READ_TEXT);
  });

  it('waits for the read when the user tries to send, without cancelling it', async () => {
    const { read, calls } = pendingRead();
    const { container, sent } = renderComposer(read);
    fireEvent.change(picker(container), { target: { files: [png()] } });
    fireEvent.change(box(), { target: { value: 'Why does saving fail?' } });

    fireEvent.keyDown(box(), { key: 'Enter' });
    fireEvent.click(sendButton());
    expect(sent).toEqual([]);
    expect(calls[0].signal.aborted).toBe(false);
    expect(screen.getByText('Wait for the image to be read, then send.')).toBeInTheDocument();

    await act(async () => calls[0].resolve({ text: READ_TEXT }));
    expect(box()).toHaveValue('Why does saving fail?');
    fireEvent.keyDown(box(), { key: 'Enter' });
    expect(sent).toHaveLength(1);
    expect(sent[0].attachment.imageText).toBe(READ_TEXT);
  });

  it('accepts a pasted or dropped image', async () => {
    const { read, calls } = pendingRead();
    const { container } = renderComposer(read);
    const file = png('pasted.png');
    fireEvent.paste(box(), { clipboardData: { items: [{ kind: 'file', type: 'image/png', getAsFile: () => file }] } });
    expect(calls).toHaveLength(1);
    await act(async () => calls[0].resolve({ text: 'first' }));

    const form = container.querySelector('form');
    fireEvent.dragOver(form, { dataTransfer: { types: ['Files'], files: [png('dropped.png')] } });
    expect(form).toHaveClass('is-dragging');
    fireEvent.drop(form, { dataTransfer: { types: ['Files'], files: [png('dropped.png')] } });
    expect(form).not.toHaveClass('is-dragging');
    expect(calls[1].file.name).toBe('dropped.png');
  });

  it('refuses other file types and large files before uploading', () => {
    const { read, calls } = pendingRead();
    const { container } = renderComposer(read);
    const svg = new File(['<svg/>'], 'x.svg', { type: 'image/svg+xml' });
    fireEvent.change(picker(container), { target: { files: [svg] } });
    expect(screen.getByText("This file can't be read as an image. Use a PNG or JPEG image.")).toBeInTheDocument();
    fireEvent.change(picker(container), { target: { files: [png('big.png', 4 * 1024 * 1024 + 1)] } });
    expect(screen.getByText('The image is larger than 4 MB. Use a smaller image.')).toBeInTheDocument();
    expect(calls).toHaveLength(0);
  });

  it("drops the image when the read fails or finds nothing, and shows why; typing clears the message", async () => {
    const { read, calls } = pendingRead();
    const { container } = renderComposer(read);
    const blocked = "The image contains text that tries to give the assistant instructions, so it wasn't used.";
    fireEvent.change(picker(container), { target: { files: [png()] } });
    await act(async () => calls[0].reject(Object.assign(new Error(blocked), { code: 'PROMPT_INJECTION_DETECTED' })));
    expect(screen.getByText(blocked)).toBeInTheDocument();
    expect(screen.queryByText('stack-trace.png')).not.toBeInTheDocument();

    fireEvent.change(box(), { target: { value: 'typed' } });
    expect(screen.queryByText(blocked)).not.toBeInTheDocument();

    fireEvent.change(picker(container), { target: { files: [png()] } });
    await act(async () => calls[1].resolve({ text: '' }));
    expect(screen.getByText('No text or details were found in this image.')).toBeInTheDocument();
    expect(screen.queryByText('stack-trace.png')).not.toBeInTheDocument();
  });

  it('cancels the read when the image is removed and ignores its late answer', async () => {
    const { read, calls } = pendingRead();
    const { container, sent } = renderComposer(read);
    fireEvent.change(picker(container), { target: { files: [png()] } });
    fireEvent.click(screen.getByRole('button', { name: 'Remove image' }));

    expect(calls[0].signal.aborted).toBe(true);
    expect(screen.queryByText('stack-trace.png')).not.toBeInTheDocument();
    await act(async () => calls[0].resolve({ text: 'late' }));
    fireEvent.change(box(), { target: { value: 'plain question' } });
    fireEvent.keyDown(box(), { key: 'Enter' });
    expect(sent[0].attachment).toBeUndefined();
  });

  it('keeps voice input working alongside an image', () => {
    window.webkitSpeechRecognition = class {
      start() {}
      stop() {
        this.onend?.();
      }
      abort() {}
    };
    const { read } = pendingRead();
    const { container } = renderComposer(read);
    const mic = () => screen.getByRole('button', { name: /voice input/i });

    fireEvent.change(picker(container), { target: { files: [png()] } });
    expect(mic()).toBeEnabled();
    fireEvent.click(mic());
    expect(mic()).toHaveAttribute('aria-pressed', 'true');
  });
});

describe('Chat page image input (authenticated)', () => {
  it('uploads once, sends imageText with the question, and shows a thumbnail that is never saved', async () => {
    let streamBody = null;
    server.use(
      http.get('/api/repos', () => HttpResponse.json([repo()])),
      http.get('/api/approvals', () => HttpResponse.json([])),
      http.get('/api/chat/image-read', () => HttpResponse.json({ enabled: true })),
      http.post('/api/chat/stream', async ({ request }) => {
        streamBody = await request.json();
        return sseResponse([
          frame('done', { found: true, grounded: false, citations: [], answer: 'It fails in OwnerController.', answeredBy: 'llm' }),
        ]);
      }),
    );
    // jsdom's FormData cannot pass through Node's fetch, so the upload itself is answered here
    const realFetch = globalThis.fetch;
    let uploads = 0;
    const spy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      if (input === '/api/chat/image-read' && init?.method === 'POST') {
        uploads += 1;
        expect(init.body).toBeInstanceOf(FormData);
        expect(init.headers['Content-Type']).toBeUndefined();
        return Promise.resolve(Response.json({ text: READ_TEXT }));
      }
      return realFetch(input, init);
    });
    try {
      const { user } = await signIn({ route: '/chat' });
      await screen.findByRole('button', { name: 'Attach an image' });
      fireEvent.change(picker(document), { target: { files: [png()] } });
      await screen.findByText('Image ready');
      await waitFor(() => expect(document.querySelector('.composer-image img')).not.toBeNull());

      await user.type(box(), 'why does this fail?');
      await user.click(sendButton());

      await screen.findByText('It fails in OwnerController.');
      expect(streamBody).toMatchObject({ question: 'why does this fail?', imageText: READ_TEXT });
      expect(uploads).toBe(1);
      const turn = screen.getByRole('article');
      expect(within(turn).getByAltText('Attached image: stack-trace.png')).toHaveAttribute('src', expect.stringMatching(/^data:/));

      await waitFor(() => expect(stored()).toContain('stack-trace.png'));
      expect(stored()).not.toContain('data:');
    } finally {
      spy.mockRestore();
    }
  });
});
