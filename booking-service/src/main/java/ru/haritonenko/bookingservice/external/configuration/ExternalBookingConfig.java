package ru.haritonenko.bookingservice.external.configuration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import ru.haritonenko.bookingservice.external.client.catalog.CatalogServiceHttpClient;
import ru.haritonenko.bookingservice.external.client.users.UserServiceHttpClient;
import ru.haritonenko.bookingservice.external.client.payment.PaymentServiceHttpClient;
import ru.haritonenko.bookingservice.external.client.notification.NotificationServiceHttpClient;
import ru.haritonenko.bookingservice.external.circuit.props.ExternalCircuitBreakerProperties;
import ru.haritonenko.bookingservice.external.circuit.SimpleCircuitBreaker;
import ru.haritonenko.bookingservice.external.configuration.props.CatalogServiceHttpClientProperties;
import ru.haritonenko.bookingservice.external.configuration.props.HttpClientProperties;
import ru.haritonenko.bookingservice.external.configuration.props.UserServiceHttpClientProperties;
import ru.haritonenko.bookingservice.external.configuration.props.PaymentServiceHttpClientProperties;
import ru.haritonenko.bookingservice.external.configuration.props.NotificationServiceHttpClientProperties;
import ru.haritonenko.commonlibs.security.internal.InternalServiceAuthFilter;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.http.HttpClient;
import java.util.concurrent.Executor;

@Configuration
@EnableConfigurationProperties({
        CatalogServiceHttpClientProperties.class,
        UserServiceHttpClientProperties.class,
        PaymentServiceHttpClientProperties.class,
        NotificationServiceHttpClientProperties.class,
        ExternalCircuitBreakerProperties.class
})
public class ExternalBookingConfig {

    private final RestClient.Builder builder;
    private final ExternalCircuitBreakerProperties circuitBreakerProperties;
    private final Executor httpTransportExecutor;

    public ExternalBookingConfig(
            RestClient.Builder builder,
            ExternalCircuitBreakerProperties circuitBreakerProperties,
            @Qualifier("bookingHttpTransportExecutor") Executor httpTransportExecutor
    ) {
        this.builder = builder;
        this.circuitBreakerProperties = circuitBreakerProperties;
        this.httpTransportExecutor = httpTransportExecutor;
    }

    @Value("${app.security.internal-service.token:}")
    private String internalServiceToken;

    @Bean
    public CatalogServiceHttpClient catalogServiceHttpClient(
            CatalogServiceHttpClientProperties props
    ) {
        return createClient(props, CatalogServiceHttpClient.class, "catalog-service");
    }

    @Bean
    public UserServiceHttpClient userServiceHttpClient(
            UserServiceHttpClientProperties props
    ) {
        return createClient(props, UserServiceHttpClient.class, "user-service");
    }

    @Bean
    public PaymentServiceHttpClient paymentServiceHttpClient(
            PaymentServiceHttpClientProperties props
    ) {
        return createClient(props, PaymentServiceHttpClient.class, "payment-service");
    }

    @Bean
    public NotificationServiceHttpClient notificationServiceHttpClient(
            NotificationServiceHttpClientProperties props
    ) {
        return createClient(props, NotificationServiceHttpClient.class, "notification-service");
    }

    private <T> T createClient(HttpClientProperties props, Class<T> clientClass, String serviceName) {
        var httpClient = HttpClient.newBuilder()
                .connectTimeout(props.getConnectTimeout())
                .executor(httpTransportExecutor)
                .build();

        var requestFactory = new JdkClientHttpRequestFactory(httpClient, httpTransportExecutor);
        requestFactory.setReadTimeout(props.getReadTimeout());

        var restClient = builder
                .baseUrl(props.getBaseUrl())
                .defaultHeader(InternalServiceAuthFilter.INTERNAL_SERVICE_TOKEN_HEADER, internalServiceToken)
                .requestFactory(requestFactory)
                .build();

        T client = HttpServiceProxyFactory
                .builderFor(RestClientAdapter.create(restClient))
                .build()
                .createClient(clientClass);

        if (!circuitBreakerProperties.isEnabled()) {
            return client;
        }
        return wrapWithCircuitBreaker(client, clientClass, serviceName);
    }

    private <T> T wrapWithCircuitBreaker(T client, Class<T> clientClass, String serviceName) {
        SimpleCircuitBreaker circuitBreaker = new SimpleCircuitBreaker(
                serviceName,
                circuitBreakerProperties.getFailureThreshold(),
                circuitBreakerProperties.getOpenStateDuration()
        );
        Object proxy = Proxy.newProxyInstance(
                clientClass.getClassLoader(),
                new Class<?>[]{clientClass},
                (target, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return method.invoke(client, args);
                    }
                    return circuitBreaker.execute(() -> {
                        try {
                            return method.invoke(client, args);
                        } catch (IllegalAccessException ex) {
                            throw new IllegalStateException(ex);
                        } catch (InvocationTargetException ex) {
                            Throwable cause = ex.getCause();
                            if (cause instanceof RuntimeException runtimeException) {
                                throw runtimeException;
                            }
                            throw new IllegalStateException(cause);
                        }
                    });
                }
        );
        return clientClass.cast(proxy);
    }
}
