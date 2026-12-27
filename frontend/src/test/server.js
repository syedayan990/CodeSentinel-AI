import { setupServer } from 'msw/node';

/** The one MSW server for the test run. Tests add handlers with server.use(...). */
export const server = setupServer();
