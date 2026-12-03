package com.hubby.backend.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration
public class S3Config {
    @Bean
    AwsCredentialsProvider s3CredentialsProvider(
            @Value("${hubby.storage.s3.access-key:}") String accessKey,
            @Value("${hubby.storage.s3.secret-key:}") String secretKey) {
        if (!accessKey.isBlank() && !secretKey.isBlank()) {
            return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey));
        }
        return DefaultCredentialsProvider.create();
    }

    @Bean(destroyMethod = "close")
    S3Client s3Client(AwsCredentialsProvider credentials,
                      @Value("${hubby.storage.s3.region:us-east-1}") String region) {
        return S3Client.builder().region(Region.of(region)).credentialsProvider(credentials).build();
    }

    @Bean(destroyMethod = "close")
    S3Presigner s3Presigner(AwsCredentialsProvider credentials,
                            @Value("${hubby.storage.s3.region:us-east-1}") String region) {
        return S3Presigner.builder().region(Region.of(region)).credentialsProvider(credentials).build();
    }
}
