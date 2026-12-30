package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.Optional;

import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * PermissionFilter with a mocked RepoRepository (no database).
 * The userId it receives comes from the JWT subject in ChatController;
 * that wiring is covered by ChatControllerSecurityTest / ChatControllerTest.
 */
@ExtendWith(MockitoExtension.class)
class PermissionFilterTest {

    @Mock
    private RepoRepository repoRepository;

    @InjectMocks
    private PermissionFilter filter;

    @Test
    void ownedAndIndexedRepoIsPermitted() {
        Repo owned = repo(10L, 7L, "octo/shop", SHA);
        when(repoRepository.findById(10L)).thenReturn(Optional.of(owned));

        assertThat(filter.requireIndexedRepo(7L, 10L)).isSameAs(owned);

        verify(repoRepository).findById(10L);
        verifyNoMoreInteractions(repoRepository);
    }

    @Test
    void missingRepoIs404RepoNotFound() {
        when(repoRepository.findById(10L)).thenReturn(Optional.empty());

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> filter.requireIndexedRepo(7L, 10L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getCode()).isEqualTo("REPO_NOT_FOUND");
    }

    @Test
    void foreignRepoIsIndistinguishableFromMissingRepo() {
        when(repoRepository.findById(10L)).thenReturn(Optional.of(repo(10L, 99L, "other/secret", SHA)));
        ApiException foreign = catchThrowableOfType(ApiException.class,
                () -> filter.requireIndexedRepo(7L, 10L));

        when(repoRepository.findById(11L)).thenReturn(Optional.empty());
        ApiException missing = catchThrowableOfType(ApiException.class,
                () -> filter.requireIndexedRepo(7L, 11L));

        assertThat(foreign.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(foreign.getCode()).isEqualTo("REPO_NOT_FOUND");
        // Same status/code/message => no existence oracle for other users' repos.
        assertThat(foreign.getMessage()).isEqualTo(missing.getMessage());
        assertThat(foreign.getMessage()).doesNotContain("other/secret");
    }

    @Test
    void ownedButUnindexedRepoIs409RepoNotIndexed() {
        when(repoRepository.findById(10L)).thenReturn(Optional.of(repo(10L, 7L, "octo/shop", null)));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> filter.requireIndexedRepo(7L, 10L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(e.getCode()).isEqualTo("REPO_NOT_INDEXED");
    }

    @Test
    void foreignUnindexedRepoReports404Not409() {
        // Ownership must be checked before indexed state, otherwise a 409
        // would reveal that someone else's repo id exists.
        when(repoRepository.findById(10L)).thenReturn(Optional.of(repo(10L, 99L, "other/x", null)));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> filter.requireIndexedRepo(7L, 10L));

        assertThat(e.getCode()).isEqualTo("REPO_NOT_FOUND");
    }

    @Test
    void nullUserIdNeverMatchesAnOwner() {
        when(repoRepository.findById(10L)).thenReturn(Optional.of(repo(10L, 7L, "octo/shop", SHA)));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> filter.requireIndexedRepo(null, 10L));

        assertThat(e.getCode()).isEqualTo("REPO_NOT_FOUND");
    }
}
