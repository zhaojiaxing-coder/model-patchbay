package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.contract.EvaluationContract.CreateEvaluationRequest;
import com.modelpatchbay.business.evaluation.contract.EvaluationContract.EvaluationView;

import java.util.List;
import java.util.Map;

public interface EvaluationService {
    EvaluationView submit(CreateEvaluationRequest request);

    List<EvaluationView> recent();

    EvaluationView get(String jobId);

    Map<String, Object> report(String jobId);

    EvaluationView cancel(String jobId);
}
