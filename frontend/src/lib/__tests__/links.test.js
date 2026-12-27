import { describe, expect, it } from 'vitest';
import { resolveBackendUrl, safeExternalUrl } from '../links';

describe('links from API data', () => {
  it('only accepts absolute http(s) URLs', () => {
    expect(safeExternalUrl('https://github.com/o/r/pull/1#issuecomment-2')).toBe('https://github.com/o/r/pull/1#issuecomment-2');
    expect(safeExternalUrl('javascript:alert(1)')).toBeNull();
    expect(safeExternalUrl('data:text/html,hi')).toBeNull();
    expect(safeExternalUrl('/relative')).toBeNull();
    expect(safeExternalUrl(null)).toBeNull();
  });

  it('resolves a backend path for the scope upgrade against the OAuth origin, not the page', () => {
    expect(resolveBackendUrl('/oauth2/authorization/github?scope_upgrade=public_repo')).toBe('http://localhost:8080/oauth2/authorization/github?scope_upgrade=public_repo');
    expect(resolveBackendUrl('http://localhost:8080/oauth2/authorization/github?scope_upgrade=repo')).toContain('scope_upgrade=repo');
    expect(resolveBackendUrl('//evil.example/x')).toBeNull();
    expect(resolveBackendUrl('javascript:alert(1)')).toBeNull();
  });
});
