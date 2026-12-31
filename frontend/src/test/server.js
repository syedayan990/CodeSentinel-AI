import { http, HttpResponse } from 'msw';
import { setupServer } from 'msw/node';

/**
 * The one MSW server for the test run. Tests add handlers with server.use(...). The chat page asks whether image
 * input is on; it is off unless a test says otherwise.
 */
export const server = setupServer(http.get('/api/chat/image-read', () => HttpResponse.json({ enabled: false })));
