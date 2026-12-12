package com.modelpatchbay.business.domain.session;

import lombok.Data;

@Data
public class TurnClaim {

    private boolean replay;
    private boolean previousFaqMiss;
    private TurnEntity turn;
}
