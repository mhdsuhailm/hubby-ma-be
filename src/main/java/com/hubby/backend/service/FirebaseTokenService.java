package com.hubby.backend.service;

import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import org.springframework.stereotype.Service;

@Service
public class FirebaseTokenService {

    private static final int MAX_CERTIFICATE_FETCH_ATTEMPTS = 3;

    private final FirebaseAuth firebaseAuth;

    public FirebaseTokenService(FirebaseApp firebaseApp) {
        this.firebaseAuth = FirebaseAuth.getInstance(firebaseApp);
    }

    public FirebaseToken verifyToken(String idToken) throws FirebaseAuthException {
        for (int attempt = 1; ; attempt++) {
            try {
                return firebaseAuth.verifyIdToken(idToken);
            } catch (FirebaseAuthException exception) {
                boolean certificateFetchFailed = exception.getAuthErrorCode() == AuthErrorCode.CERTIFICATE_FETCH_FAILED;
                if (!certificateFetchFailed || attempt >= MAX_CERTIFICATE_FETCH_ATTEMPTS) {
                    throw exception;
                }

                try {
                    Thread.sleep(250L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    exception.addSuppressed(interrupted);
                    throw exception;
                }
            }
        }
    }
}