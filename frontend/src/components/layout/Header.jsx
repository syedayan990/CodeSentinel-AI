import { useLocation } from 'react-router-dom';
import { ChevronRight, FolderGit2, Menu } from 'lucide-react';
import { findNavItem } from '../../layouts/navigation';
import { SIDEBAR_ID } from '../../layouts/breakpoints';
import { useWorkspace } from '../../context/WorkspaceContext';
import { useAuth } from '../../context/AuthContext';
import { Brand } from '../brand/Brand';
import { Button } from '../ui/Button';
import { Badge } from '../ui/Indicators';
import { Notifications } from './Notifications';
import { UserMenu } from './UserMenu';

export function Header({ onOpenMobileNav, mobileNavOpen = false, menuButtonRef }) {
  const { pathname } = useLocation();
  const { selectedRepo } = useWorkspace();
  const { mode } = useAuth();
  const page = findNavItem(pathname);

  return (
    <header className="header">
      <Button
        ref={menuButtonRef}
        variant="ghost"
        icon
        onClick={onOpenMobileNav}
        aria-label="Open navigation"
        aria-expanded={mobileNavOpen}
        aria-controls={SIDEBAR_ID}
        className="header-menu-button"
      >
        <Menu size={18} />
      </Button>
      <div className="header-brand">
        <Brand />
      </div>

      <nav className="crumbs" aria-label="Breadcrumb">
        {page ? (
          <>
            <span>{page.section}</span>
            <ChevronRight size={13} aria-hidden="true" />
            <b aria-current="page">{page.label}</b>
          </>
        ) : (
          <b>Not found</b>
        )}
        {page?.repoScoped && selectedRepo && (
          <span className="repo-chip" title={selectedRepo.fullName}>
            <FolderGit2 size={12} aria-hidden="true" />
            {selectedRepo.fullName}
          </span>
        )}
      </nav>

      <div className="header-spacer" />

      {mode === 'demo' && (
        <Badge tone="warn" className="max-[640px]:hidden" title="All data on these screens is sample data generated in your browser">
          Demo mode
        </Badge>
      )}
      <Notifications />
      <div className="w-px h-6 bg-line max-[640px]:hidden" aria-hidden="true" />
      <UserMenu />
    </header>
  );
}
