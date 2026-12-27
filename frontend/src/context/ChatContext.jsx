import { useAuth } from './AuthContext';
import { DemoChatProvider } from './DemoChat';
import { LiveChatProvider } from './LiveChat';

export { useChat } from './chatStore';

/** Scripted answers in demo mode, the streaming API in an authenticated session. */
export function ChatProvider({ children }) {
  const { mode, sessionKey } = useAuth();
  if (mode === 'session') return <LiveChatProvider key={`live-${sessionKey}`}>{children}</LiveChatProvider>;
  return <DemoChatProvider key={`demo-${sessionKey}`}>{children}</DemoChatProvider>;
}
