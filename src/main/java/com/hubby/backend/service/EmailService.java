package com.hubby.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
public class EmailService {

    private final JavaMailSender mailSender;
    private final String fromEmail;

    public EmailService(
            JavaMailSender mailSender,
            @Value("${hubby.mail.from}") String fromEmail) {
        this.mailSender = mailSender;
        this.fromEmail = fromEmail;
    }

    /** Sends the registration OTP. Throws {@link org.springframework.mail.MailException} on delivery failure. */
    public void sendOtp(String recipient, String otp) {
        SimpleMailMessage message = new SimpleMailMessage();

        message.setFrom(fromEmail);
        message.setTo(recipient);
        message.setSubject("Hubby - Email Verification");

        message.setText(
                "Hello,\n\n" +
                        "Your Hubby verification code is: " + otp + "\n\n" +
                        "This code is valid for 5 minutes.\n" +
                        "Do not share this code with anyone. Hubby will never ask you for it.\n\n" +
                        "If you did not request this, you can ignore this email.\n\n" +
                        "Regards,\nHubby Team");

        mailSender.send(message);
    }

    public void sendPasswordResetOtp(String recipient, String otp) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromEmail);
        message.setTo(recipient);
        message.setSubject("Hubby - Password Reset Code");
        message.setText("Hello,\n\nYour Hubby password reset code is: " + otp +
                "\n\nThis code is valid for 5 minutes. Do not share it with anyone.\n\n" +
                "If you did not request a password reset, you can ignore this email.\n\nRegards,\nHubby Team");
        mailSender.send(message);
    }
}
