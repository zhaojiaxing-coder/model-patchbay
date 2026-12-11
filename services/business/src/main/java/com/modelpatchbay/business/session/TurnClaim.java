package com.modelpatchbay.business.session;

import lombok.Data;

@Data
public class TurnClaim {

    private boolean replay;
    private TurnEntity turn;
}
