package io.hackathon.model;

public record FriendRequest(Long id, Long senderId, Long recipientId, FriendRequestStatus status) {}
