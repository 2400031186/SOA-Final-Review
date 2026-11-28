package com.recurringflex.subscriptions;

import com.recurringflex.support.ApiProblems;
import com.recurringflex.support.JwtSecurity;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@EnableScheduling
@Import({ApiProblems.class, JwtSecurity.class})
public class SubscriptionApplication {
    public static void main(String[] args) {
        SpringApplication.run(SubscriptionApplication.class, args);
    }
}
