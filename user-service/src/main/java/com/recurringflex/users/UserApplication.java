package com.recurringflex.users;

import com.recurringflex.support.ApiProblems;
import com.recurringflex.support.JwtSecurity;
import org.springframework.context.annotation.Import;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@Import({ApiProblems.class, JwtSecurity.class})
public class UserApplication {
    public static void main(String[] args) {
        SpringApplication.run(UserApplication.class, args);
    }
}
