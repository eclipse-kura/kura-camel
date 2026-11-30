/*******************************************************************************
 * Copyright (c) 2011, 2026 Red Hat Inc and/or its affiliates and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *  Red Hat Inc
 *  Eurotech
 *******************************************************************************/
package org.eclipse.kura.camel.camelcloud;

import static java.util.Objects.requireNonNull;
import static org.apache.camel.ServiceStatus.Started;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.CAMEL_KURA_CLOUD_CONTROL;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.CAMEL_KURA_CLOUD_DEVICEID;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.CAMEL_KURA_CLOUD_MESSAGEID;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.CAMEL_KURA_CLOUD_PRIORITY;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.CAMEL_KURA_CLOUD_QOS;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.CAMEL_KURA_CLOUD_RETAIN;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_APP_ID;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_APP_TOPIC;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_CONTROL;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_DEVICE_ID;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_PRIORITY;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_QOS;
import static org.eclipse.kura.camel.camelcloud.KuraCloudClientConstants.PROP_RETAIN;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.engine.DefaultShutdownStrategy;
import org.apache.camel.spi.CamelEvent;
import org.apache.camel.spi.CamelEvent.CamelContextStartedEvent;
import org.apache.camel.spi.CamelEvent.CamelContextStoppingEvent;
import org.apache.camel.spi.ShutdownStrategy;
import org.apache.camel.support.EventNotifierSupport;
import org.eclipse.kura.KuraErrorCode;
import org.eclipse.kura.KuraException;
import org.eclipse.kura.cloudconnection.listener.CloudConnectionListener;
import org.eclipse.kura.cloudconnection.listener.CloudDeliveryListener;
import org.eclipse.kura.cloudconnection.message.KuraMessage;
import org.eclipse.kura.cloudconnection.subscriber.listener.CloudSubscriberListener;
import org.eclipse.kura.message.KuraPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A default implementation of the {@link CamelCloudService}
 * <p>
 * Published messages are sent to a Camel endpoint (by default
 * {@code vm:<applicationId>:<topic>}), and
 * subscriptions are implemented by adding a Camel route consuming from that
 * same endpoint.
 * </p>
 * <p>
 * All the listeners subscribed to the same application ID, topic and device ID
 * share one route, which delivers every message to each of them. The route is
 * added when the first listener subscribes and removed when the last one
 * unsubscribes. Routes are added and removed asynchronously, once the Camel
 * context has started.
 * </p>
 * <p>
 * The message properties understood by {@link #publish(KuraMessage)} and
 * {@link #registerSubscriber(Map, CloudSubscriberListener)} are the ones used
 * by the Kura cloud connections
 * (see the {@code PROP_*} constants of {@link KuraCloudClientConstants}):
 * application ID, application topic, QoS,
 * retain, priority and control, plus the optional device ID.
 * </p>
 * <p>
 * The connection state follows the lifecycle of the Camel context: registered
 * {@link CloudConnectionListener}s are notified when the context has started
 * and when it is stopping. Suspending and resuming the context are not
 * notified: Camel emits the resumed event before the context is back in the
 * started state. Message delivery is never
 * confirmed, so {@link #publish(KuraMessage)} returns {@code null} and
 * {@link CloudDeliveryListener}s are never called.
 * </p>
 */
public class DefaultCamelCloudService implements CamelCloudService {

    private static final Logger logger = LoggerFactory.getLogger(DefaultCamelCloudService.class);

    private static final int DEFAULT_PRIORITY = 5;

    private final CamelContext camelContext;
    private final ProducerTemplate producerTemplate;
    private final ExecutorService executorService;
    private final Map<String, String> baseEndpoints = new ConcurrentHashMap<>();
    private final Map<SubscriptionKey, Set<CloudSubscriberListener>> subscriptions = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<CloudConnectionListener> connectionListeners = new CopyOnWriteArrayList<>();
    private final ConnectionStateNotifier connectionStateNotifier = new ConnectionStateNotifier();
    private final Random messageIdRandom = new Random();

    public DefaultCamelCloudService(CamelContext camelContext) {
        this.camelContext = camelContext;
        this.producerTemplate = camelContext.createProducerTemplate();
        this.executorService = camelContext.getExecutorServiceManager().newThreadPool(this, "CamelCloudService", 0, 1);
        this.camelContext.getManagementStrategy().addEventNotifier(this.connectionStateNotifier);
    }

    // Cloud connection manager API

    @Override
    public void connect() {
        // the connection state is bound to the lifecycle of the Camel context
    }

    @Override
    public void disconnect() {
        // the connection state is bound to the lifecycle of the Camel context
    }

    @Override
    public boolean isConnected() {
        return this.camelContext.getStatus() == Started;
    }

    @Override
    public void registerCloudConnectionListener(CloudConnectionListener cloudConnectionListener) {
        this.connectionListeners.add(cloudConnectionListener);
    }

    @Override
    public void unregisterCloudConnectionListener(CloudConnectionListener cloudConnectionListener) {
        this.connectionListeners.remove(cloudConnectionListener);
    }

    // Cloud endpoint API

    @Override
    public String publish(KuraMessage message) throws KuraException {
        requireNonNull(message, "'message' must not be null");

        final Map<String, Object> props = message.getProperties();

        final String applicationId = asString(props.get(PROP_APP_ID));
        final String topic = asString(props.get(PROP_APP_TOPIC));
        final String deviceId = asString(props.get(PROP_DEVICE_ID));

        if (applicationId == null || topic == null) {
            throw new KuraException(
                    KuraErrorCode.INVALID_PARAMETER, "'" + PROP_APP_ID + "' and '" + PROP_APP_TOPIC + "' are required");
        }

        final String target = target(applicationId, buildTopicName(applicationId, deviceId, topic));
        final int messageId = this.messageIdRandom.nextInt(Integer.MAX_VALUE);

        final Map<String, Object> headers = new HashMap<>();
        headers.put(CAMEL_KURA_CLOUD_CONTROL, asBoolean(props.get(PROP_CONTROL), false));
        headers.put(CAMEL_KURA_CLOUD_MESSAGEID, messageId);
        headers.put(CAMEL_KURA_CLOUD_DEVICEID, deviceId);
        headers.put(CAMEL_KURA_CLOUD_QOS, asInt(props.get(PROP_QOS), 0));
        headers.put(CAMEL_KURA_CLOUD_RETAIN, asBoolean(props.get(PROP_RETAIN), false));
        headers.put(CAMEL_KURA_CLOUD_PRIORITY, asInt(props.get(PROP_PRIORITY), DEFAULT_PRIORITY));

        logger.trace("Publishing: {} -> {} / {}", target, message.getPayload(), this.camelContext);

        this.producerTemplate.sendBodyAndHeaders(target, message.getPayload(), headers);

        // handing the message over to a Camel endpoint is not a delivery confirmation
        return null;
    }

    @Override
    public void registerSubscriber(
            Map<String, Object> subscriptionProperties, CloudSubscriberListener cloudSubscriberListener) {
        requireNonNull(subscriptionProperties, "'subscriptionProperties' must not be null");
        requireNonNull(cloudSubscriberListener, "'cloudSubscriberListener' must not be null");

        final String applicationId = asString(subscriptionProperties.get(PROP_APP_ID));
        final String topic = asString(subscriptionProperties.get(PROP_APP_TOPIC));
        final String deviceId = asString(subscriptionProperties.get(PROP_DEVICE_ID));

        if (applicationId == null || topic == null) {
            logger.warn("Ignoring subscription without '{}' or '{}'", PROP_APP_ID, PROP_APP_TOPIC);
            return;
        }

        final SubscriptionKey key = new SubscriptionKey(applicationId, deviceId, topic);
        final boolean[] firstListener = {false};
        this.subscriptions.compute(key, (k, listeners) -> {
            final Set<CloudSubscriberListener> result = listeners != null ? listeners : new CopyOnWriteArraySet<>();
            firstListener[0] = listeners == null;
            result.add(cloudSubscriberListener);
            return result;
        });

        if (firstListener[0]) {
            scheduleRouteUpdate(key);
        }
    }

    @Override
    public void unregisterSubscriber(CloudSubscriberListener cloudSubscriberListener) {
        for (final SubscriptionKey key : this.subscriptions.keySet()) {
            final boolean[] lastListener = {false};
            this.subscriptions.computeIfPresent(key, (k, listeners) -> {
                if (!listeners.remove(cloudSubscriberListener) || !listeners.isEmpty()) {
                    return listeners;
                }
                lastListener[0] = true;
                return null;
            });

            if (lastListener[0]) {
                scheduleRouteUpdate(key);
            }
        }
    }

    @Override
    public void registerCloudDeliveryListener(CloudDeliveryListener cloudDeliveryListener) {
        // message delivery is never confirmed, so there is nothing to notify
    }

    @Override
    public void unregisterCloudDeliveryListener(CloudDeliveryListener cloudDeliveryListener) {
        // message delivery is never confirmed, so there is nothing to notify
    }

    // Camel specific API

    @Override
    public void registerBaseEndpoint(String applicationId, String baseEndpoint) {
        this.baseEndpoints.put(applicationId, baseEndpoint);
    }

    public void dispose() {
        this.camelContext.getManagementStrategy().removeEventNotifier(this.connectionStateNotifier);
        this.subscriptions.clear();
        this.camelContext.getExecutorServiceManager().shutdown(this.executorService);
    }

    // Helpers

    /**
     * Maps the Camel context lifecycle events to {@link CloudConnectionListener} calls
     */
    private final class ConnectionStateNotifier extends EventNotifierSupport {

        ConnectionStateNotifier() {
            setIgnoreExchangeEvents(true);
            setIgnoreRouteEvents(true);
            setIgnoreServiceEvents(true);
            setIgnoreStepEvents(true);
        }

        @Override
        public void notify(final CamelEvent event) {
            if (event instanceof CamelContextStartedEvent) {
                notifyConnectionListeners(CloudConnectionListener::onConnectionEstablished);
            } else if (event instanceof CamelContextStoppingEvent) {
                notifyConnectionListeners(CloudConnectionListener::onDisconnected);
            }
        }

        private void notifyConnectionListeners(final Consumer<CloudConnectionListener> event) {
            for (final CloudConnectionListener listener : DefaultCamelCloudService.this.connectionListeners) {
                try {
                    event.accept(listener);
                } catch (Exception e) {
                    logger.warn("Connection listener {} failed", listener, e);
                }
            }
        }
    }

    /**
     * Identifies a subscription by the properties that select its Camel route.
     * All the listeners registered with the same key share a single route.
     */
    private record SubscriptionKey(String applicationId, String deviceId, String topic) {

        String internalQueue() {
            return buildTopicName(this.applicationId, this.deviceId, this.topic);
        }

        String routeId() {
            return "kura-cloud-subscription:" + internalQueue();
        }
    }

    private static String buildTopicName(final String applicationId, final String deviceId, final String topic) {
        requireNonNull(topic, "'topic' must not be null");
        if (deviceId == null) {
            return String.format("%s:%s", applicationId, topic);
        } else {
            return String.format("%s:%s:%s", deviceId, applicationId, topic);
        }
    }

    private void scheduleRouteUpdate(final SubscriptionKey key) {
        /*
         * This construct is needed due to CAMEL-10206
         *
         * Routes are added and removed in the background since we currently may
         * be in the process of starting the camel context. If that is the case
         * then a newly added route won't be started since the camel context is
         * in the "starting" mode. Events won't get processed.
         *
         * So we do fork off the route update after the camel context has been
         * started. The executor is needed since, according to the camel javadoc
         * on StartupListener, the camel context may still be in "starting" mode
         * when the "onCamelContextStarted" method is called. The executor has a
         * single thread, so the updates are serialized.
         */
        try {
            this.camelContext.addStartupListener((context, alreadyStarted) -> this.executorService.submit(() -> {
                updateRoute(key);
                return null;
            }));
        } catch (Exception e) {
            logger.warn("Failed to schedule the route update for '{}'", key.internalQueue(), e);
        }
    }

    /**
     * Adds or removes the route of a subscription so that it matches the
     * current state of {@link #subscriptions}
     */
    private void updateRoute(final SubscriptionKey key) {
        final boolean subscribed = this.subscriptions.containsKey(key);
        final boolean routeExists = this.camelContext.getRoute(key.routeId()) != null;
        if (subscribed && !routeExists) {
            addRoute(key);
        } else if (!subscribed && routeExists) {
            removeRoute(key);
        }
    }

    private void removeRoute(final SubscriptionKey key) {
        final String routeId = key.routeId();
        try {
            ShutdownStrategy strategy = this.camelContext.getShutdownStrategy();
            if (strategy instanceof DefaultShutdownStrategy defaultShutdownStrategy
                    && defaultShutdownStrategy.getCurrentShutdownTaskFuture() != null) {
                logger.info("Skipping cleanup of '{}' since the camel context is being shut down", routeId);
                // we are "in shutdown" and would deadlock
                return;
            }
            this.camelContext.getRouteController().stopRoute(routeId);
            this.camelContext.removeRoute(routeId);
        } catch (Exception e) {
            logger.warn("Failed to remove subscription '{}'", routeId, e);
        }
    }

    private void addRoute(final SubscriptionKey key) {
        final String applicationId = key.applicationId();
        final String topic = key.topic();
        final String endpoint = target(applicationId, key.internalQueue());
        final String routeId = key.routeId();
        logger.debug("About to subscribe to '{}' / {}", endpoint, this.camelContext);

        try {
            this.camelContext.addRoutes(new RouteBuilder() {
                @Override
                public void configure() throws Exception {
                    from(endpoint).routeId(routeId).process(exchange -> {
                        logger.debug("Processing: {}", exchange);

                        final Object body = exchange.getIn().getBody();
                        final KuraPayload payload;
                        if (body instanceof KuraPayload kuraPayload) {
                            payload = kuraPayload;
                        } else {
                            payload = new KuraPayload();
                            payload.setBody(getContext().getTypeConverter().convertTo(byte[].class, body));
                        }

                        final Map<String, Object> props = new HashMap<>();
                        props.put(PROP_DEVICE_ID, exchange.getIn().getHeader(CAMEL_KURA_CLOUD_DEVICEID, String.class));
                        props.put("appTopic", topic);
                        props.put(PROP_QOS, exchange.getIn().getHeader(CAMEL_KURA_CLOUD_QOS, 0, int.class));
                        props.put(
                                PROP_RETAIN, exchange.getIn().getHeader(CAMEL_KURA_CLOUD_RETAIN, true, boolean.class));
                        props.put(
                                PROP_CONTROL,
                                exchange.getIn().getHeader(CAMEL_KURA_CLOUD_CONTROL, false, boolean.class));

                        dispatch(key, new KuraMessage(payload, props));
                    });
                }
            });
        } catch (Exception e) {
            logger.warn("Error while adding subscription route '{}'", routeId, e);
        }
    }

    private void dispatch(final SubscriptionKey key, final KuraMessage message) {
        for (final CloudSubscriberListener listener : this.subscriptions.getOrDefault(key, Collections.emptySet())) {
            try {
                listener.onMessageArrived(message);
            } catch (Exception e) {
                logger.warn("Subscriber {} failed to process a message on '{}'", listener, key.internalQueue(), e);
            }
        }
    }

    private String target(final String applicationId, final String topic) {
        final String baseEndpoint = this.baseEndpoints.getOrDefault(applicationId, "vm:%s");
        if (baseEndpoint.contains("%s")) {
            return String.format(baseEndpoint, topic);
        }
        return baseEndpoint + topic;
    }

    private static String asString(final Object value) {
        return value == null ? null : value.toString();
    }

    private static int asInt(final Object value, final int defaultValue) {
        return value instanceof Number numberValue ? numberValue.intValue() : defaultValue;
    }

    private static boolean asBoolean(final Object value, final boolean defaultValue) {
        return value instanceof Boolean booleanValue ? booleanValue : defaultValue;
    }
}
