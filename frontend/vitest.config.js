import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

// Unit and component tests (Vitest + jsdom + React Testing Library + MSW). Every HTTP call is
// answered by MSW; an unmocked request fails the test, so nothing can reach a real backend.
export default defineConfig({
  plugins: [react()],
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.js'],
    include: ['src/**/*.test.{js,jsx}'],
    css: false,
    restoreMocks: true,
    testTimeout: 15000,
  },
});
