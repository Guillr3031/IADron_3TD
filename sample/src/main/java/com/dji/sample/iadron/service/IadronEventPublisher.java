package com.dji.sample.iadron.service;

import com.dji.sample.iadron.model.CaptureEvent;
import com.dji.sample.iadron.model.DronePose;

/**
 * Salida de eventos hacia el servidor central de IADron.
 */
public interface IadronEventPublisher {

    void publishPose(DronePose pose);

    void publishCapture(CaptureEvent capture);
}
