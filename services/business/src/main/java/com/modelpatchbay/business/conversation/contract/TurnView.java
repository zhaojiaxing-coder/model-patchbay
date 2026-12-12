package com.modelpatchbay.business.conversation.contract;

/** A response is visible only after its turn transaction commits. */
public record TurnView(String status, SendMessageResponse response, String failureCode) { }
