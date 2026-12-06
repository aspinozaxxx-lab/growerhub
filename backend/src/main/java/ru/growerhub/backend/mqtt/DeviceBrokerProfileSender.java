package ru.growerhub.backend.mqtt;

import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import ru.growerhub.backend.device.contract.DeviceBrokerProfile;
import ru.growerhub.backend.common.contract.DomainException;

@Component
public class DeviceBrokerProfileSender implements DeviceBrokerProfile.Sender {
    private final ObjectProvider<MqttPublisher> publisher;
    public DeviceBrokerProfileSender(ObjectProvider<MqttPublisher> publisher) { this.publisher=publisher; }
    @Override public void enroll(String device,Map<String,Object> profile) {
        var mqtt=publisher.getIfAvailable();
        if (mqtt==null) throw new DomainException("conflict","Брокер недоступен");
        mqtt.publishEnrollment(device,profile);
    }
    @Override public void policy(String device,String mode,long revision,String correlation) {
        var mqtt=publisher.getIfAvailable();
        if (mqtt==null) throw new DomainException("conflict","Брокер недоступен");
        mqtt.publishBrokerPolicy(device,mode,revision,correlation);
    }
}
