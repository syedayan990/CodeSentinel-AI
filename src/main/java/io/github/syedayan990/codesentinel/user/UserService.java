package io.github.syedayan990.codesentinel.user;

import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Transactional
    public User upsertFromGitHub(OAuth2User githubUser) {
        Number idAttr = githubUser.getAttribute("id");
        if (idAttr == null) {
            throw new IllegalStateException
                    ("GitHub user id missing in OAuth2 response");
        }
        Long githubId = idAttr.longValue();

        String login = githubUser.getAttribute("login");
        String name = githubUser.getAttribute("name");
        String email = githubUser.getAttribute("email");
        String avatarUrl = githubUser.getAttribute("avatar_url");

        User user = userRepository.findByGithubId(githubId)
                .orElseGet(() -> new User(githubId));
        user.updateProfile(login, name, email, avatarUrl);
        return userRepository.save(user);
    }
}