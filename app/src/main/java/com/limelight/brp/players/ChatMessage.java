package com.limelight.brp.players;

/** A message as stored here. {@code author} is "" for this person; {@code at} is the writer's clock, corrected when it is ahead. */
public record ChatMessage(long seq, String conversation, String id, String author, String authorName, String text, long at, long stored, String replyTo, String state) {
    ChatMessage withSeq(long seq) {
        return new ChatMessage(seq, conversation, id, author, authorName, text, at, stored, replyTo, state);
    }

    ChatMessage withState(String state) {
        return new ChatMessage(seq, conversation, id, author, authorName, text, at, stored, replyTo, state);
    }
}
