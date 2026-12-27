import { HashRouter, Route, Routes } from 'react-router-dom';
import { PreferencesProvider } from './context/PreferencesContext';
import { ToastProvider } from './context/ToastContext';
import { AuthProvider } from './context/AuthContext';
import { WorkspaceProvider } from './context/WorkspaceContext';
import { ChatProvider } from './context/ChatContext';
import { ReviewProvider } from './context/ReviewContext';
import AppLayout from './layouts/AppLayout';
import LoginPage from './pages/LoginPage';
import AuthCallbackPage from './pages/AuthCallbackPage';

/*
 * HashRouter keeps every route under index.html (#/chat, #/review ...), so the build can later be
 * served from Spring Boot's static folder without adding a server-side fallback route.
 *
 * The workspace, chat and review providers wrap the signed-in application only. Each picks its demo
 * or live implementation from the auth mode and is keyed on the session, so the sign-in page is
 * never remounted while a token is being checked, and nothing survives a sign-out.
 */
function Workspace() {
  return (
    <WorkspaceProvider>
      <ChatProvider>
        <ReviewProvider>
          <AppLayout />
        </ReviewProvider>
      </ChatProvider>
    </WorkspaceProvider>
  );
}

export default function App() {
  return (
    <PreferencesProvider>
      <ToastProvider>
        <AuthProvider>
          <HashRouter>
            <Routes>
              <Route path="/login" element={<LoginPage />} />
              <Route path="/auth/callback" element={<AuthCallbackPage />} />
              <Route path="/*" element={<Workspace />} />
            </Routes>
          </HashRouter>
        </AuthProvider>
      </ToastProvider>
    </PreferencesProvider>
  );
}
