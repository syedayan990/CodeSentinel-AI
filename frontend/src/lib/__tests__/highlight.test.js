import { describe, expect, it } from 'vitest';
import { highlightLine, languageFor } from '../highlight';

const typed = (tokens, type) => tokens.filter((t) => t.type === type).map((t) => t.text);

describe('highlighting the indexed languages', () => {
  it('picks the language from the file extension and keeps Java for .java and anything unknown', () => {
    expect(languageFor('app/cart.py')).toBe('python');
    expect(languageFor('cmd/app/main.go')).toBe('go');
    expect(languageFor('src/App.jsx')).toBe('javascript');
    expect(languageFor('lib/server.mjs')).toBe('javascript');
    expect(languageFor('src/api.ts')).toBe('typescript');
    expect(languageFor('src/Widget.tsx')).toBe('typescript');
    expect(languageFor('src/main/java/a/App.java')).toBe('java');
    expect(languageFor('db/V1__init.sql')).toBe('sql');
    expect(languageFor('compose.yaml')).toBe('yaml');
    expect(languageFor('Dockerfile')).toBe('java');
  });

  it('colours Python keywords, decorators and # comments', () => {
    const tokens = highlightLine('@dataclass def total(self): return None  # cents', 'python');
    expect(typed(tokens, 'keyword')).toEqual(['def', 'self', 'return', 'None']);
    expect(typed(tokens, 'annotation')).toEqual(['@dataclass']);
    expect(typed(tokens, 'comment')).toEqual(['# cents']);
  });

  it('colours Go keywords without reading an exported function as a type', () => {
    const tokens = highlightLine('func (s *Server) Route() error { return nil }', 'go');
    expect(typed(tokens, 'keyword')).toEqual(['func', 'return', 'nil']);
    expect(typed(tokens, 'type')).toEqual([]);
    expect(typed(tokens, 'fn')).toEqual(['Route']);
  });

  it('colours JavaScript and TypeScript keywords, also under a short fence tag', () => {
    expect(typed(highlightLine('export const add = async (a) => await a;', 'js'), 'keyword')).toEqual([
      'export',
      'const',
      'async',
      'await',
    ]);
    const ts = highlightLine('export interface User { id: string }', 'tsx');
    expect(typed(ts, 'keyword')).toEqual(['export', 'interface']);
    expect(typed(ts, 'type')).toEqual(['User']);
  });

  it('keeps Java exactly as before', () => {
    const tokens = highlightLine('@Service public class Cart { int total = 0; } # not a comment', 'java');
    expect(typed(tokens, 'annotation')).toEqual(['@Service']);
    expect(typed(tokens, 'keyword')).toEqual(['public', 'class', 'int']);
    expect(typed(tokens, 'type')).toEqual(['Cart']);
    expect(typed(tokens, 'comment')).toEqual([]);
  });
});
