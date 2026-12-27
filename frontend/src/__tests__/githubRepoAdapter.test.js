import {describe, expect, it} from 'vitest';
import {toGitHubRepo} from '../services/codesentinelApi';

describe('toGitHubRepo (GET /api/github/repos entry -> UI shape)', () => {
    it('maps the snake_case wire shape the backend writes', () => {
        expect(
            toGitHubRepo({
                id: 1,
                full_name: 'e2e-org/ledger-api',
                default_branch: 'main',
                private: true,
                description: 'Ledger',
                html_url: 'https://github.com/e2e-org/ledger-api'
            }),
        ).toEqual({
            id: 1,
            fullName: 'e2e-org/ledger-api',
            defaultBranch: 'main',
            isPrivate: true,
            description: 'Ledger',
            htmlUrl: 'https://github.com/e2e-org/ledger-api'
        });
    });

    it('also accepts camelCase keys', () => {
        expect(toGitHubRepo({id: 2, fullName: 'a/b', isPrivate: false})).toMatchObject({
            id: 2,
            fullName: 'a/b',
            isPrivate: false
        });
    });

    it('defaults missing optional fields to null/false', () => {
        expect(toGitHubRepo({id: 3, full_name: 'a/b'})).toEqual({
            id: 3,
            fullName: 'a/b',
            defaultBranch: null,
            isPrivate: false,
            description: null,
            htmlUrl: null
        });
    });

    it('rejects entries with no usable full name', () => {
        for (const raw of [null, undefined, 'x', {}, {id: 4}, {id: 5, full_name: null}, {id: 6, full_name: ''}, {
            id: 7,
            full_name: 42
        }]) {
            expect(toGitHubRepo(raw)).toBeNull();
        }
    });
});
