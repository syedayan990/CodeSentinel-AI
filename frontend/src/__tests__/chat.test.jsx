import {describe, expect, it, vi} from 'vitest';
import {fireEvent, screen, waitFor, within} from '@testing-library/react';
import {http, HttpResponse} from 'msw';
import {server} from '../test/server';
import {problem, repo} from '../test/fixtures';
import {controlledSse, frame, sseResponse} from '../test/sse';
import {signIn} from '../test/renderApp';

// The backend's ChatAnswer.NOT_FOUND_MESSAGE (answer-policy v2), shown exactly as sent
const NOT_FOUND_MESSAGE = "This question is not about this repository, or the indexed code has nothing on it. Ask about this repository's code, structure or configuration.";
const NOT_FOUND_TEXT = /not about this repository, or the indexed code has nothing on it/i;

const META = {requestId: 'r-1', excerptsSent: 2, vectorHits: 4, keywordHits: 1, bestDistance: 0.2};
const CITATION = {
    id: 1,
    filePath: 'src/main/java/org/octo/LedgerService.java',
    startLine: 10,
    endLine: 24,
    symbol: 'LedgerService.post',
    url: 'https://github.com/octo-org/ledger-api/blob/abc/src/main/java/org/octo/LedgerService.java#L10-L24'
};

function workspace() {
    server.use(
        http.get('/api/repos', () => HttpResponse.json([repo()])),
        http.get('/api/approvals', () => HttpResponse.json([])),
    );
}

async function ask(user, question) {
    const box = await screen.findByRole('textbox');
    await user.click(box);
    await user.type(box, question);
    await user.click(screen.getByRole('button', {name: /send question/i}));
}

describe('Code Chat (authenticated, POST /api/chat/stream)', () => {
    it('streams tokens, then shows the authoritative done answer with citations and route', async () => {
        workspace();
        let body = null;
        server.use(
            http.post('/api/chat/stream', async ({request}) => {
                body = await request.json();
                return sseResponse([
                    frame('meta', META),
                    frame('token', {t: 'Entries are posted '}),
                    frame('token', {t: 'in LedgerService'}),
                    frame('done', {
                        found: true,
                        grounded: true,
                        citations: [CITATION],
                        usage: {promptTokens: 900, completionTokens: 60, totalTokens: 960},
                        model: 'gpt-test-mini',
                        latencyMs: 1450,
                        answer: 'Entries are posted in LedgerService [1].',
                        answeredBy: 'llm',
                    }),
                ]);
            }),
        );
        const {user} = await signIn({route: '/chat'});
        expect(await screen.findByText(/unsaved conversation/i)).toBeInTheDocument();
        expect(screen.queryByText(/simulated answers/i)).not.toBeInTheDocument();
        expect(screen.queryByText(/failed card charges/i)).not.toBeInTheDocument(); // demo suggestion
        await ask(user, 'Where are ledger entries posted?');
        await waitFor(() => expect(body).toEqual({repoId: 11, question: 'Where are ledger entries posted?'}));
        expect(await screen.findByText(/model answer/i)).toBeInTheDocument();
        expect(screen.getByText('gpt-test-mini')).toBeInTheDocument();
        expect(screen.getByText('960 tokens')).toBeInTheDocument();
        // Phase I: the default compact mode shows one source chip per paragraph (numbers are a Settings option)
        expect(screen.getByRole('button', {name: 'Sources: LedgerService.java'})).toBeInTheDocument();
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        expect(within(evidence).getByText(/backed by 1 source/i)).toBeInTheDocument();
        expect(within(evidence).getByText('LedgerService.java')).toBeInTheDocument();
        const link = within(evidence).getByRole('link', {name: /open on github/i});
        expect(link).toHaveAttribute('href', CITATION.url);
    });

    it('a not-found answer replaces the previous answer\'s evidence and badge (no stale citations)', async () => {
        workspace();
        let n = 0;
        server.use(
            http.post('/api/chat/stream', () =>
                sseResponse(
                    ++n === 1
                        ? [
                            frame('meta', META),
                            frame('done', {
                                found: true,
                                grounded: false,
                                citations: [CITATION],
                                usage: null,
                                model: 'gpt-test-mini',
                                latencyMs: 900,
                                answer: 'Partly in LedgerService [1].',
                                answeredBy: 'llm'
                            }),
                        ]
                        : [
                            frame('meta', {...META, excerptsSent: 0, vectorHits: 0, keywordHits: 0}),
                            frame('done', {
                                found: false,
                                grounded: false,
                                citations: [],
                                usage: null,
                                model: null,
                                latencyMs: 30,
                                answer: NOT_FOUND_MESSAGE,
                                answeredBy: 'not_found_gate'
                            }),
                        ],
                ),
            ),
        );
        const {user} = await signIn({route: '/chat'});
        const evidence = screen.getByRole('complementary', {name: /evidence/i});

        await ask(user, 'Where are ledger entries posted?');
        expect(await within(evidence).findByText('LedgerService.java')).toBeInTheDocument();
        expect(within(evidence).getByText(/not fully backed by sources/i)).toBeInTheDocument();

        await ask(user, 'How is the Kafka consumer configured?');
        expect(await screen.findByText(NOT_FOUND_TEXT)).toBeInTheDocument();
        await waitFor(() => expect(within(evidence).getByText(/not in indexed code/i)).toBeInTheDocument());
        expect(within(evidence).queryByText('LedgerService.java')).not.toBeInTheDocument();
        expect(within(evidence).queryByText(/not fully backed by sources/i)).not.toBeInTheDocument();
        expect(within(evidence).getByText(/nothing is cited/i)).toBeInTheDocument();
        // the earlier answer still keeps its own citation in the transcript
        // Phase I: the default compact mode shows one source chip per paragraph (numbers are a Settings option)
        expect(screen.getByRole('button', {name: 'Sources: LedgerService.java'})).toBeInTheDocument();
    });

    it('New conversation clears the previous evidence', async () => {
        workspace();
        server.use(
            http.post('/api/chat/stream', () =>
                sseResponse([
                    frame('meta', META),
                    frame('done', {
                        found: true,
                        grounded: true,
                        citations: [CITATION],
                        usage: null,
                        model: 'gpt-test-mini',
                        latencyMs: 900,
                        answer: 'In LedgerService [1].',
                        answeredBy: 'llm'
                    }),
                ]),
            ),
        );
        const {user} = await signIn({route: '/chat'});
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        await ask(user, 'Where are ledger entries posted?');
        expect(await within(evidence).findByText('LedgerService.java')).toBeInTheDocument();

        await user.click(screen.getByRole('button', {name: /new conversation/i}));
        expect(within(evidence).queryByText('LedgerService.java')).not.toBeInTheDocument();
        expect(within(evidence).queryByText(/backed by \d/i)).not.toBeInTheDocument();
        expect(within(evidence).getByText(/sources appear here once an answer arrives/i)).toBeInTheDocument();
    });

    it('shows a cache answer that arrives only in done, and says no model was called', async () => {
        workspace();
        server.use(
            http.post('/api/chat/stream', () =>
                sseResponse([
                    frame('meta', META),
                    frame('done', {
                        found: true,
                        grounded: true,
                        citations: [],
                        usage: null,
                        model: null,
                        latencyMs: 12,
                        answer: 'Cached answer text.',
                        answeredBy: 'cache'
                    }),
                ]),
            ),
        );
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Cached question?');
        expect(await screen.findByText('Cached answer text.')).toBeInTheDocument();
        expect(screen.getByText(/exact cache hit/i)).toBeInTheDocument();
        expect(screen.getByText(/no model call/i)).toBeInTheDocument();
    });

    it('shows a stream error event with the backend code', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META), frame('error', {
            code: 'LLM_UNAVAILABLE',
            message: 'The AI model is temporarily unavailable.'
        })])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Will this fail?');
        expect(await screen.findByText(/temporarily unavailable/i)).toBeInTheDocument();
        expect(screen.getByText('LLM_UNAVAILABLE')).toBeInTheDocument();
        expect(screen.getByText(/this answer did not complete/i)).toBeInTheDocument();
    });

    it('a rejected AI key is shown as a configuration problem, not a scripted answer', async () => {
        workspace();
        const message = "The AI provider rejected CodeSentinel's API key. An administrator must set a valid OPENAI_API_KEY on the server.";
        server.use(http.post('/api/chat/stream', () => HttpResponse.json(problem(503, 'AI_NOT_CONFIGURED', message), {status: 503})));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'What does this repository do?');
        expect(await screen.findByText(/OPENAI_API_KEY/)).toBeInTheDocument();
        expect(screen.getByText('AI_NOT_CONFIGURED')).toBeInTheDocument();
        expect(screen.queryByText(/model answer/i)).not.toBeInTheDocument();
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        expect(within(evidence).getByText(/this answer did not complete/i)).toBeInTheDocument();
    });

    it('switching repositories keeps each conversation and its evidence separate', async () => {
        const other = repo({id: 12, fullName: 'octo-org/web-app', status: 'READY'});
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo(), other])),
            http.get('/api/approvals', () => HttpResponse.json([])),
        );
        const asked = [];
        server.use(
            http.post('/api/chat/stream', async ({request}) => {
                const body = await request.json();
                asked.push(body.repoId);
                return sseResponse([
                    frame('meta', META),
                    body.repoId === 11
                        ? frame('done', {
                            found: true,
                            grounded: true,
                            citations: [CITATION],
                            usage: null,
                            model: 'gpt-test-mini',
                            latencyMs: 900,
                            answer: 'Ledger answer [1].',
                            answeredBy: 'llm'
                        })
                        : frame('done', {
                            found: false,
                            grounded: false,
                            citations: [],
                            usage: null,
                            model: null,
                            latencyMs: 20,
                            answer: NOT_FOUND_MESSAGE,
                            answeredBy: 'not_found_gate'
                        }),
                ]);
            }),
        );
        const {user} = await signIn({route: '/chat'});
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        await ask(user, 'Where are ledger entries posted?');
        expect(await within(evidence).findByText('LedgerService.java')).toBeInTheDocument();

        await user.selectOptions(screen.getByRole('combobox', {name: /^repository$/i}), '12');
        // the other repository starts empty: no transcript and no evidence from the first one
        expect(await within(evidence).findByText(/sources appear here once an answer arrives/i)).toBeInTheDocument();
        expect(screen.queryByText('Ledger answer')).not.toBeInTheDocument();
        await ask(user, 'Where is the checkout page?');
        expect(await screen.findByText(NOT_FOUND_TEXT)).toBeInTheDocument();
        expect(within(evidence).queryByText('LedgerService.java')).not.toBeInTheDocument();
        expect(asked).toEqual([11, 12]); // each question went to the selected repository only

        await user.selectOptions(screen.getByRole('combobox', {name: /^repository$/i}), '11');
        expect(await within(evidence).findByText('LedgerService.java')).toBeInTheDocument();
        expect(screen.queryByText(NOT_FOUND_TEXT)).not.toBeInTheDocument();
    });

    it('shows a rate-limit refusal before streaming, with the retry time', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => HttpResponse.json(problem(429, 'RATE_LIMITED', 'Too many questions.', {retryAfterSeconds: 30}), {status: 429})));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Again and again?');
        expect(await screen.findByText(/too many questions\. try again in 30 s\./i)).toBeInTheDocument();
    });

    it('Stop aborts the request and the server sees the disconnect', async () => {
        workspace();
        const cancelled = vi.fn();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META), frame('token', {t: 'Half an answer'})], {
            hold: true,
            onCancel: cancelled
        })));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Long answer please');
        expect(await screen.findByText(/half an answer/i)).toBeInTheDocument();
        await user.click(screen.getByRole('button', {name: /^stop$/i}));
        expect(await screen.findByText(/stopped/i)).toBeInTheDocument();
        await waitFor(() => expect(cancelled).toHaveBeenCalled());
    });

    // ---------------------------------------------------------------- answer-policy fix (Phase F)

    function doneFrame(answer, extra = {}) {
        return frame('done', {
            found: true, grounded: true, citations: [CITATION], usage: null, model: 'gpt-test-mini',
            latencyMs: 500, answer, answeredBy: 'llm', ...extra,
        });
    }

    it('sends the last 3 completed turns as history, trimmed, and nothing for the first question', async () => {
        workspace();
        const bodies = [];
        server.use(
            http.post('/api/chat/stream', async ({request}) => {
                const body = await request.json();
                bodies.push(body);
                const n = bodies.length;
                if (n === 3) {
                    return sseResponse([frame('meta', META), frame('error', {code: 'LLM_UNAVAILABLE', message: 'Down.'})]);
                }
                // the second answer is longer than the 4,000-character history limit
                return sseResponse([frame('meta', META), doneFrame(n === 2 ? 'L'.repeat(4500) : `Answer ${n} [1].`)]);
            }),
        );
        const {user} = await signIn({route: '/chat'});
        for (const q of ['First question?', 'Second question?', 'Third fails?', 'Fourth question?', 'Fifth question?']) {
            await ask(user, q);
            await waitFor(() => expect(screen.getByRole('textbox')).toBeEnabled());
            await waitFor(() => expect(screen.queryByText(/searching the indexed code/i)).not.toBeInTheDocument());
        }
        await waitFor(() => expect(bodies).toHaveLength(5));

        expect(bodies[0]).toEqual({repoId: 11, question: 'First question?'});      // no history field at all
        expect(bodies[1].history).toEqual([{question: 'First question?', answer: 'Answer 1 [1].'}]);
        // the failed third turn is never sent; the long answer is trimmed to 4,000 characters
        expect(bodies[3].history.map((t) => t.question)).toEqual(['First question?', 'Second question?']);
        expect(bodies[3].history[1].answer).toHaveLength(4000);
        // the fifth question sends only the last 3 completed turns, oldest first
        expect(bodies[4].history.map((t) => t.question)).toEqual(['First question?', 'Second question?', 'Fourth question?']);
    });

    it('New conversation and switching repository start a new history context', async () => {
        const other = repo({id: 12, fullName: 'octo-org/web-app', status: 'READY'});
        server.use(
            http.get('/api/repos', () => HttpResponse.json([repo(), other])),
            http.get('/api/approvals', () => HttpResponse.json([])),
        );
        const bodies = [];
        server.use(http.post('/api/chat/stream', async ({request}) => {
            bodies.push(await request.json());
            return sseResponse([frame('meta', META), doneFrame(`Answer ${bodies.length} [1].`)]);
        }));
        const {user} = await signIn({route: '/chat'});
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        await ask(user, 'Ledger one?');
        await within(evidence).findByText('LedgerService.java');
        await user.click(screen.getByRole('button', {name: /new conversation/i}));
        await ask(user, 'Ledger two?');
        await waitFor(() => expect(bodies).toHaveLength(2));
        expect(bodies[1].history).toBeUndefined();                                 // cleared

        await waitFor(() => expect(screen.getByRole('textbox')).toBeEnabled());
        await user.selectOptions(screen.getByRole('combobox', {name: /^repository$/i}), '12');
        await user.selectOptions(screen.getByRole('combobox', {name: /^repository$/i}), '11');
        await ask(user, 'Ledger three?');
        await waitFor(() => expect(bodies).toHaveLength(3));
        expect(bodies[2].history).toBeUndefined();                                 // switching away and back resets it
        expect(screen.getByText('Ledger two?')).toBeInTheDocument();               // the transcript itself stays
    });

    it('shows ANSWER_TOO_LONG with its message, from the stream and from a 422 before streaming', async () => {
        workspace();
        const message = 'The answer was too long. Ask about a smaller part of the code.';
        let n = 0;
        server.use(http.post('/api/chat/stream', () => (++n === 1
            ? sseResponse([frame('meta', META), frame('error', {code: 'ANSWER_TOO_LONG', message})])
            : HttpResponse.json(problem(422, 'ANSWER_TOO_LONG', message), {status: 422}))));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Explain everything in detail?');
        expect(await screen.findByText(message)).toBeInTheDocument();
        expect(screen.getByText('ANSWER_TOO_LONG')).toBeInTheDocument();
        await waitFor(() => expect(screen.getByRole('textbox')).toBeEnabled());
        await ask(user, 'And once more?');
        await waitFor(() => expect(n).toBe(2));
        await waitFor(() => expect(screen.getAllByText(message)).toHaveLength(2));
        expect(screen.getAllByText('ANSWER_TOO_LONG')).toHaveLength(2);
        expect(screen.queryByText(/could not be completed|could not be started|try again in/i)).not.toBeInTheDocument();
    });

    it('marks a truncated answer as cut short', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            doneFrame('Entries are posted in LedgerService [1].', {truncated: true})])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Where are ledger entries posted?');
        expect(await screen.findByText(/answer was cut short/i)).toBeInTheDocument();
        expect(screen.getByText(/entries are posted in/i)).toBeInTheDocument();
    });

    it('shows the "Not shown in the indexed code" line as a muted note inside the answer', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            doneFrame('Entries are posted in `LedgerService` [1].\nNot shown in the indexed code: how entries are archived.')])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'How are entries posted and archived?');
        const note = await screen.findByRole('note');
        expect(note).toHaveClass('answer-gap');
        expect(note).toHaveTextContent('Not shown in the indexed code: how entries are archived.');
        // still part of the answer, after the cited text
        const prose = note.closest('.prose');
        expect(within(prose).getByText('LedgerService')).toBeInTheDocument();
        expect(prose.lastElementChild).toBe(note);
    });

    it('renders the repository map citation as a non-link "Repository map" card without crashing', async () => {
        // numbered pills (Settings: "Show citation numbers in answers"); the default is the compact chip
        localStorage.setItem('codesentinel.preferences', JSON.stringify({motion: 'reduced', citationNumbers: true}));
        workspace();
        const map = {id: 1, filePath: 'repository-map', startLine: 0, endLine: 0, symbol: null, url: null};
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            doneFrame('The application class is `LedgerApplication` [1], posting is in LedgerService [2].',
                {citations: [map, {...CITATION, id: 2}]})])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'explain this repo');
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        const card = await within(evidence).findByTestId('repository-map-citation');
        expect(within(card).getByText('Repository map')).toBeInTheDocument();
        expect(within(card).queryByRole('link')).not.toBeInTheDocument();
        expect(within(evidence).getByText(/backed by 2 sources/i)).toBeInTheDocument();
        expect(within(evidence).getByText('LedgerService.java')).toBeInTheDocument();             // the file card
        const cite = screen.getByRole('button', {name: 'Source 1: Repository map'});
        await user.click(cite);
        expect(card).toHaveClass('is-active');
    });

    it('says the model found nothing when the model (not the gate) replied not found', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            frame('done', {found: false, grounded: false, citations: [], usage: null, model: 'gpt-test-mini',
                latencyMs: 700, answer: NOT_FOUND_MESSAGE, answeredBy: 'llm'})])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'aaj mausam kaisa hai?');
        expect(await screen.findByText(NOT_FOUND_TEXT)).toBeInTheDocument();
        expect(screen.getByText('Model: not found in code')).toBeInTheDocument();
        expect(screen.queryByText(/^model answer$/i)).not.toBeInTheDocument();
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        expect(within(evidence).getByText('The model read the matching code and found nothing that answers this question.'))   // Phase M wording
            .toBeInTheDocument();
        expect(within(evidence).queryByText(/no model was called/i)).not.toBeInTheDocument();
    });

    // ---------------------------------------------------------------- answer presentation (Phase H)

    const COMPOSE = {...CITATION, id: 2, filePath: 'deploy/compose.yaml', startLine: 1, endLine: 30, symbol: null,
        url: 'https://github.com/octo-org/ledger-api/blob/abc/deploy/compose.yaml#L1-L30'};
    const MAP = {id: 3, filePath: 'repository-map', startLine: 0, endLine: 0, symbol: null, url: null};
    const STRUCTURED = '### Purpose\nEntries are posted in `LedgerService` [1][2][3].\n\n'
        + '| Service | Source |\n|---|---|\n| ledger | [1] |\n| db | [2] |\n\n'
        + 'Not shown in the indexed code: archiving.';
    const SUGGESTIONS = ['How does `LedgerService.post` work?', 'What is configured in `compose.yaml`?',
        'Explain the architecture of this project'];

    function structuredAnswer(extra = {}) {
        return sseResponse([frame('meta', META), doneFrame(STRUCTURED,
            {citations: [CITATION, COMPOSE, {...CITATION, id: 4, startLine: 40, endLine: 50}, MAP],
                suggestions: SUGGESTIONS, ...extra})]);
    }

    it('renders a structured answer with separate citation chips', async () => {
        // numbered pills (Settings: "Show citation numbers in answers"); the default is the compact chip
        localStorage.setItem('codesentinel.preferences', JSON.stringify({motion: 'reduced', citationNumbers: true}));
        workspace();
        server.use(http.post('/api/chat/stream', () => structuredAnswer()));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'what is in this repo');
        expect(await screen.findByRole('heading', {level: 3, name: 'Purpose'})).toBeInTheDocument();
        expect(screen.getByRole('table')).toBeInTheDocument();
        const transcript = document.querySelector('.transcript');
        const chips = within(transcript).getAllByRole('button', {name: /^Source \d+:/});
        expect(chips.slice(0, 3).map((c) => c.textContent)).toEqual(['1', '2', '3']);
        expect(within(transcript).getByRole('note')).toHaveTextContent('Not shown in the indexed code: archiving.');
    });

    it('lists the distinct cited files in a Sources row; a click selects that evidence card', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => structuredAnswer()));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'what is in this repo');
        const sources = await screen.findByRole('group', {name: 'Sources'});
        // LedgerService.java is cited twice (ids 1 and 4) but listed once
        expect(within(sources).getAllByRole('button').map((b) => b.textContent))
            .toEqual(['LedgerService.java', 'compose.yaml', 'Repository map']);

        await user.click(within(sources).getByRole('button', {name: 'compose.yaml'}));
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        await waitFor(() => expect(within(evidence).getByText('compose.yaml').closest('article')).toHaveClass('is-active'));
        await user.click(within(sources).getByRole('button', {name: 'Repository map'}));
        await waitFor(() => expect(within(evidence).getByTestId('repository-map-citation')).toHaveClass('is-active'));
    });

    it('copies the answer without citation markers and confirms "Copied"', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => structuredAnswer()));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'what is in this repo');
        await user.click(await screen.findByRole('button', {name: /copy answer/i}));
        expect(await screen.findByRole('button', {name: /copied/i})).toBeInTheDocument();
        const copied = await navigator.clipboard.readText();
        expect(copied).toContain('Entries are posted in `LedgerService`.');
        expect(copied).toContain('| ledger | |');   // the cell keeps one space
        expect(copied).not.toMatch(/\[\d+\]/);
        expect(copied).toContain('Not shown in the indexed code: archiving.');
    });

    it('asks a suggestion in the current thread when its chip is clicked', async () => {
        workspace();
        const bodies = [];
        server.use(http.post('/api/chat/stream', async ({request}) => {
            bodies.push(await request.json());
            return structuredAnswer();
        }));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'what is in this repo');
        const group = await screen.findByRole('group', {name: /suggested follow-up questions/i});
        expect(within(group).getAllByRole('button').map((b) => b.textContent)).toEqual(SUGGESTIONS);

        await user.click(within(group).getByRole('button', {name: SUGGESTIONS[0]}));
        await waitFor(() => expect(bodies).toHaveLength(2));
        expect(bodies[1].question).toBe(SUGGESTIONS[0]);
        expect(bodies[1].history).toEqual([{question: 'what is in this repo', answer: STRUCTURED}]);   // same thread
        expect(await screen.findByText(SUGGESTIONS[0], {selector: '.turn-question-text'})).toBeInTheDocument();
    });

    it('shows no footer for a not-found answer and no suggestions when none were sent', async () => {
        workspace();
        let n = 0;
        server.use(http.post('/api/chat/stream', () => (++n === 1
            ? sseResponse([frame('meta', META), frame('done', {found: false, grounded: false, citations: [], usage: null,
                model: null, latencyMs: 5, answer: NOT_FOUND_MESSAGE, answeredBy: 'not_found_gate'})])
            : sseResponse([frame('meta', META), doneFrame('Entries are posted in LedgerService [1].')]))));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'aaj mausam kaisa hai?');
        expect(await screen.findByText(NOT_FOUND_TEXT)).toBeInTheDocument();
        expect(screen.queryByRole('button', {name: /copy answer/i})).not.toBeInTheDocument();

        await waitFor(() => expect(screen.getByRole('textbox')).toBeEnabled());
        await ask(user, 'Where are ledger entries posted?');
        expect(await screen.findByRole('group', {name: 'Sources'})).toBeInTheDocument();
        expect(screen.queryByRole('group', {name: /suggested follow-up questions/i})).not.toBeInTheDocument();
    });

    // ---------------------------------------------------------------- live steps and streaming (Phase I)

    const status = (stage, elapsedMs, detail = null) => frame('status', {stage, detail, elapsedMs});

    function liveStream() {
        const s = controlledSse();
        server.use(http.post('/api/chat/stream', () => s.response()));
        return s;
    }

    it('shows each step as it happens, with a live counter, then collapses to "Worked for …" when text starts', async () => {
        workspace();
        const s = liveStream();
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'request gateway se analytics tak kaise jaati hai?');

        const steps = await screen.findByTestId('steps');
        expect(within(steps).getByText('Understanding the question', {selector: '.step-label'})).toBeInTheDocument();   // before any event
        s.push(status('understanding', 2));
        s.push(status('rewriting', 10));
        s.push(status('searching', 600));
        s.push(status('reading', 900, {excerpts: 12, files: 7}));
        s.push(frame('meta', META));
        s.push(status('thinking', 950));
        await within(steps).findByText('Thinking…', {selector: '.step-label'});
        expect(within(steps).getByText('Understood the question', {selector: '.step-label'})).toBeInTheDocument();
        expect(within(steps).getByText('Rewrote the search query', {selector: '.step-label'})).toBeInTheDocument();
        expect(within(steps).getByText('Searched the code', {selector: '.step-label'})).toBeInTheDocument();
        expect(within(steps).getByText('Read 12 excerpts from 7 files', {selector: '.step-label'})).toBeInTheDocument();
        expect(within(steps).getByText(/^\d+s$/, {selector: '.step-clock'})).toBeInTheDocument();                       // the live counter
        s.push(status('thinking', 2950));                                                     // heartbeat: same step
        expect(within(steps).getAllByText('Thinking…', {selector: '.step-label'})).toHaveLength(1);

        s.push(status('writing', 6200));
        s.push(frame('token', {t: 'Requests go from the gateway '}));
        // text shows before done, and the steps collapse to one line
        expect(await screen.findByText(/Requests go from the gateway/)).toBeInTheDocument();
        const summary = await within(steps).findByRole('button', {name: /worked for 6\.2 s, read 7 files/i});
        expect(summary).toHaveAttribute('aria-expanded', 'false');
        expect(within(steps).queryByText('Read 12 excerpts from 7 files', {selector: '.step-label'})).not.toBeInTheDocument();
        await user.click(summary);
        expect(within(steps).getByText('Read 12 excerpts from 7 files', {selector: '.step-label'})).toBeInTheDocument();

        s.push(frame('token', {t: 'to analytics [1].'}));
        s.push(frame('done', {found: true, grounded: true, citations: [CITATION], usage: null, model: 'gpt-test-mini',
            latencyMs: 7000, answer: 'Requests go from the gateway to analytics [1].', answeredBy: 'llm'}));
        s.close();
        expect(await screen.findByRole('button', {name: /copy answer/i})).toBeInTheDocument();
        expect(screen.getByText(/to analytics/)).toBeInTheDocument();
    });

    it('after done the steps are exactly one line, "Worked for …, read N files", with no step label left over', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([
            status('understanding', 2), status('searching', 400), status('reading', 900, {excerpts: 16, files: 14}),
            frame('meta', META), status('thinking', 950), status('writing', 9600),
            frame('token', {t: 'Entries are posted in LedgerService [1].'}),
            doneFrame('Entries are posted in LedgerService [1].'),
        ])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Where are ledger entries posted?');
        await screen.findByRole('button', {name: /copy answer/i});
        const steps = screen.getByTestId('steps');
        // what a reader copies: only the summary (the live region is empty once the answer is done)
        expect(steps.textContent).toBe('Worked for 9.6 s, read 14 files');                              // Phase M wording
        expect(within(steps).getByRole('button', {name: 'Worked for 9.6 s, read 14 files'})).toHaveAttribute('aria-expanded', 'false');
    });

    it('a Stop keeps the steps open and marks where it stopped', async () => {
        workspace();
        const s = liveStream();
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'What is in this repo?');
        s.push(status('understanding', 2));
        s.push(status('searching', 300));
        const steps = await screen.findByTestId('steps');
        await within(steps).findByText('Searching the code', {selector: '.step-label'});
        await user.click(screen.getByRole('button', {name: /stop/i}));
        expect(await within(steps).findByText(/searched the code \(stopped\)/i, {selector: '.step-label'})).toBeInTheDocument();
        expect(within(steps).queryByRole('button', {name: /worked for/i})).not.toBeInTheDocument();
    });

    it('a budget refusal after the response started shows its exact message, with the step where it failed', async () => {
        workspace();
        const s = liveStream();
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'What is in this repo?');
        s.push(status('understanding', 2));
        s.push(status('searching', 40));
        const message = 'Your daily AI token budget is used up. It resets at 00:00 UTC.';   // DailyBudgetExceededException.MESSAGE
        s.push(frame('error', {code: 'DAILY_TOKEN_BUDGET_EXCEEDED', message}));
        s.close();
        expect(await screen.findByText(message)).toBeInTheDocument();
        expect(screen.getByText('DAILY_TOKEN_BUDGET_EXCEEDED')).toBeInTheDocument();
        const steps = screen.getByTestId('steps');
        expect(within(steps).getByText('Searched the code', {selector: '.step-label'}).closest('li')).toHaveClass('is-failed');
        expect(screen.queryByText(/could not be completed/i)).not.toBeInTheDocument();
    });

    it('replaces streamed text in place when the final answer turns out to be not found', async () => {
        workspace();
        const s = liveStream();
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'aaj mausam kaisa hai?');
        s.push(status('understanding', 2));
        s.push(frame('meta', META));
        s.push(frame('token', {t: 'Sorry, the weather '}));
        expect(await screen.findByText(/Sorry, the weather/)).toBeInTheDocument();
        s.push(frame('done', {found: false, grounded: false, citations: [], usage: null, model: 'gpt-test-mini',
            latencyMs: 900, answer: NOT_FOUND_MESSAGE, answeredBy: 'llm'}));
        s.close();
        expect(await screen.findByText(NOT_FOUND_TEXT)).toBeInTheDocument();
        expect(screen.queryByText(/Sorry, the weather/)).not.toBeInTheDocument();
    });

    it('stops following when you scroll up and offers "Jump to latest"', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            doneFrame('Entries are posted in LedgerService [1].')])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Where are ledger entries posted?');
        await screen.findByRole('button', {name: /copy answer/i});

        const scroller = document.querySelector('.chat-scroll');
        const scrollTo = vi.fn();
        scroller.scrollTo = scrollTo;
        Object.defineProperty(scroller, 'scrollHeight', {configurable: true, value: 2000});
        Object.defineProperty(scroller, 'clientHeight', {configurable: true, value: 500});
        scroller.scrollTop = 200;                                  // the reader scrolled up
        fireEvent.scroll(scroller);
        const jump = await screen.findByRole('button', {name: /jump to latest/i});
        await user.click(jump);
        expect(scrollTo).toHaveBeenCalledWith(expect.objectContaining({top: 2000}));
        expect(screen.queryByRole('button', {name: /jump to latest/i})).not.toBeInTheDocument();
    });

    // ---------------------------------------------------------------- quiet citations (Phase I, I2)

    it('a compact source chip opens the evidence panel on its first source', async () => {
        workspace();
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            doneFrame('Entries are posted in LedgerService [1].')])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Where are ledger entries posted?');
        const chip = await screen.findByRole('button', {name: 'Sources: LedgerService.java'});
        expect(document.querySelector('.transcript p')).not.toHaveTextContent('[1]');
        await user.click(chip);
        const evidence = screen.getByRole('complementary', {name: /evidence/i});
        await waitFor(() => expect(within(evidence).getByText('LedgerService.java').closest('article')).toHaveClass('is-active'));
    });

    it('labels two cited files with the same name by their folder in the Sources row', async () => {
        workspace();
        const pom = (id, path) => ({...CITATION, id, filePath: path, startLine: 1, endLine: 20, symbol: null,
            url: `https://github.com/octo-org/ledger-api/blob/abc/${path}#L1-L20`});
        server.use(http.post('/api/chat/stream', () => sseResponse([frame('meta', META),
            doneFrame('Both services use Spring Boot [1][2].', {citations: [pom(1, 'Analytics-Service/pom.xml'),
                pom(2, 'API-Management-Service/pom.xml')]})])));
        const {user} = await signIn({route: '/chat'});
        await ask(user, 'Which Spring Boot version do the services use?');
        const sources = await screen.findByRole('group', {name: 'Sources'});
        expect(within(sources).getAllByRole('button').map((b) => b.textContent))
            .toEqual(['Analytics-Service/pom.xml', 'API-Management-Service/pom.xml']);
        expect(within(sources).getByRole('button', {name: 'Analytics-Service/pom.xml'}))
            .toHaveAttribute('title', 'Analytics-Service/pom.xml');
    });

    it('asks you to connect and index a repository when there is none', async () => {
        server.use(
            http.get('/api/repos', () => HttpResponse.json([])),
            http.get('/api/approvals', () => HttpResponse.json([])),
        );
        await signIn({route: '/chat'});
        expect(await screen.findByText(/no repository to ask about/i)).toBeInTheDocument();
    });
});
