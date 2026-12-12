package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.model.TurnEntity;
import lombok.Data;

@Data
public class TurnClaim {

    private boolean replay;
    private boolean previousFaqMiss;
    private TurnEntity turn;
}
