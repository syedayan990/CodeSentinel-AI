import { useEffect, useState } from 'react';
import { ExternalLink } from 'lucide-react';
import { loadGitHubAppInfo } from '../../lib/githubAppInfo';

/**
 * Phase O2: in GitHub App mode, the link to install the CodeSentinel GitHub App (from the backend's configuration,
 * never a hard-coded host; https only). Renders nothing in OAuth mode or when no link is configured.
 */
export function GitHubAppInstallLink({ className = '' }) {
  const [info, setInfo] = useState(null);

  useEffect(() => {
    let live = true;
    loadGitHubAppInfo().then((i) => live && setInfo(i));
    return () => {
      live = false;
    };
  }, []);

  if (!info || info.authMode !== 'app' || !/^https:\/\//.test(info.installUrl || '')) return null;
  return (
    <a className={`inline-flex items-center gap-1 ${className}`} href={info.installUrl} target="_blank" rel="noreferrer noopener">
      Install the GitHub App <ExternalLink size={12} aria-hidden="true" />
    </a>
  );
}
