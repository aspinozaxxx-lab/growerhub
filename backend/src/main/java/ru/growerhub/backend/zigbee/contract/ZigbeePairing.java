package ru.growerhub.backend.zigbee.contract;

import java.util.UUID;

public record ZigbeePairing(UUID coordinator, String state, Boolean open, Long endsAt, String inventoryHash) {}
