/// <reference types="vitest/config" />
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

const target = process.env.STATEHELM_URL ?? 'http://localhost:8080';

export default defineConfig({
  base: './',
  plugins: [react()],
  server: {
    proxy: {
      '/api': { target, changeOrigin: true },
      '^/$': { target, changeOrigin: true, bypass: (req) => (req.method === 'POST' ? undefined : '/index.html') },
    },
  },
  test: { environment: 'jsdom', globals: true },
});
