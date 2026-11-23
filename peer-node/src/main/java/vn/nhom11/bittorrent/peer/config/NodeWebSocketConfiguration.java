package vn.nhom11.bittorrent.peer.config;

import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.*;
import org.springframework.messaging.simp.config.*;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.messaging.support.*;
import org.springframework.web.socket.config.annotation.*;

@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSocketMessageBroker
public class NodeWebSocketConfiguration implements WebSocketMessageBrokerConfigurer {
    private final NodeEventHub events;

    public NodeWebSocketConfiguration(NodeEventHub events) {
        this.events = events;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic");
        registry.setPreservePublishOrder(true);
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws");
        registry.addEndpoint("/ws-sockjs").withSockJS();
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ExecutorChannelInterceptor() {
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                var headers = StompHeaderAccessor.wrap(message);
                StompCommand command = headers.getCommand();
                if (command == StompCommand.SEND) throw new IllegalArgumentException("Client publishing is disabled");
                if (command == StompCommand.SUBSCRIBE && !"/topic/node-events".equals(headers.getDestination()))
                    throw new IllegalArgumentException("Invalid topic");
                return message;
            }
            @Override
            public void afterMessageHandled(Message<?> message, MessageChannel channel, MessageHandler handler, Exception error) {
                var headers = StompHeaderAccessor.wrap(message);
                if (error == null && handler instanceof org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler
                        && headers.getCommand() == StompCommand.SUBSCRIBE && "/topic/node-events".equals(headers.getDestination()))
                    events.log("SYNC", "WebSocket subscription ready");
            }
        });
    }
}
