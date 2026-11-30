package ru.growerhub.backend.common.contract;

public interface PasswordHasher {
    String hash(String plainPassword);
    String forFarm(String storedHash, java.util.UUID generation);
    boolean verifyFarm(String password, String verifier);
    boolean verify(String plainPassword, String storedHash);
}
