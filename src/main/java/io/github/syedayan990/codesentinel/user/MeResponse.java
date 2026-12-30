package io.github.syedayan990.codesentinel.user;

public record MeResponse(Long id,
                         Long githubId,
                         String login,
                         String name,
                         String avatarUrl,
                         String role) {

    public static MeResponse from(User u) {
        return new MeResponse(u.getId(),
                u.getGithubId(), u.getLogin(), u.getName(),
                u.getAvatarUrl(), u.getRole().name());
    }
}