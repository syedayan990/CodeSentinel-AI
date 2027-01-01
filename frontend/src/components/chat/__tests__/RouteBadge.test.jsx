import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { Turn } from '../Turn';
import { PreferencesProvider } from '../../../context/PreferencesContext';

const done = (answeredBy) => ({
  id: 't1',
  question: 'Does requests use Kafka?',
  status: 'done',
  text: 'This repository does not appear to use Kafka [1].',
  result: {
    found: true,
    grounded: true,
    llmCalled: false,
    answeredBy,
    citations: [{ id: 1, filePath: 'pyproject.toml', startLine: 1, endLine: 40, url: null }],
    latencyMs: 12,
  },
});

describe('the route badge of a finished answer', () => {
  it('names the technology check and says no model was called', () => {
    render(
      <PreferencesProvider>
        <Turn turn={done('technology_check')} />
      </PreferencesProvider>,
    );
    expect(screen.getByText('Technology check')).toBeInTheDocument();
    expect(screen.getByText('No model call')).toBeInTheDocument();
  });

  it('still names the symbol index', () => {
    render(
      <PreferencesProvider>
        <Turn turn={done('symbol_index')} />
      </PreferencesProvider>,
    );
    expect(screen.getByText('Symbol index')).toBeInTheDocument();
  });
});
