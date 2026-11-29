import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import App from './App.tsx'
import { ErrorBoundary } from './components/ErrorBoundary'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    {/* the last line of defence: a mistake outside any session still leaves a page that says so */}
    <ErrorBoundary what="The app" size="page">
      <App />
    </ErrorBoundary>
  </StrictMode>,
)
