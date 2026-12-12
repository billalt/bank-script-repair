import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { defineConfig } from 'vitest/config';
export default defineConfig({plugins:[react(),tailwindcss()],server:{host:'127.0.0.1'},test:{include:['src/**/*.test.{ts,tsx}'],environment:'jsdom',setupFiles:'./src/test-setup.ts'}});
