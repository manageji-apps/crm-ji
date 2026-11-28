import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The dev server proxies /api to the Spring Boot backend, so the browser only ever talks to one origin.
export default defineConfig({
  plugins: [react()],
  server: { port: 5173, proxy: { '/api': { target: process.env.CRM_API ?? 'http://localhost:8095', changeOrigin: true,
      // the browser sees one origin; do not forward its Origin header, so the backend CORS check is not involved in development
      configure: (proxy) => { proxy.on('proxyReq', (req) => req.removeHeader('origin')); } } } },
  build: { chunkSizeWarningLimit: 1500 },
});
