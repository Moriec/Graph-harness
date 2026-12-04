import { useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';

declare global {
  interface Window {
    harness?: { getBackendHealth(): Promise<boolean> };
  }
}

function App() {
  const [status, setStatus] = useState('Запуск Java…');

  useEffect(() => {
    async function checkBackend() {
      const ready = await window.harness?.getBackendHealth();
      setStatus(ready ? 'Java-бэкенд готов' : 'Java-бэкенд недоступен');
    }
    void checkBackend().catch(() => setStatus('Java-бэкенд недоступен'));
  }, []);

  return (
    <main>
      <h1>Graph Harness</h1>
      <p role="status">{status}</p>
    </main>
  );
}

createRoot(document.getElementById('root')!).render(<App />);
