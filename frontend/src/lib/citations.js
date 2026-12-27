/** Path the backend gives its generated repository map citation (rag/RepoMapBuilder, Citation.repositoryMap). */
export const REPOSITORY_MAP_PATH = 'repository-map';

/** The repository map: generated from the index, not a file. It has no URL and no line range. */
export function isRepositoryMap(citation) {
  return citation?.filePath === REPOSITORY_MAP_PATH && !citation?.url;
}
