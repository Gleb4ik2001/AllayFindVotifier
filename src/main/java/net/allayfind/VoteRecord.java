package net.allayfind;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public final class VoteRecord {
    private final UUID id;
    private final String nickname;
    private final String edition;
    private final Instant createdAt;

    public VoteRecord(UUID id, String nickname, String edition, Instant createdAt) {
        this.id = Objects.requireNonNull(id);
        this.nickname = Objects.requireNonNull(nickname);
        this.edition = Objects.requireNonNull(edition);
        this.createdAt = Objects.requireNonNull(createdAt);
    }
    public UUID id() { return id; }
    public String nickname() { return nickname; }
    public String edition() { return edition; }
    public Instant createdAt() { return createdAt; }
}
