package ru.growerhub.backend.mqtt;

public interface MqttPublisher {
    void publishCmd(String deviceId, Object cmd);
    default void publishBrokerPolicy(String deviceId,String mode,long revision,String correlation) {
        throw new UnsupportedOperationException();
    }
    default void publishEnrollment(String deviceId, java.util.Map<String,Object> profile) {
        throw new UnsupportedOperationException("broker enrollment is unavailable");
    }

    default void publishJson(String topic, Object payload, int qos, boolean retained) {
        throw new UnsupportedOperationException("generic MQTT publish is unavailable");
    }
}
