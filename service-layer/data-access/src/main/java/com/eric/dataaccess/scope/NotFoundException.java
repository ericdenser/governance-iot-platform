package com.eric.dataaccess.scope;

// Outside the caller's scope and nonexistent look the same to the client
public class NotFoundException extends RuntimeException {
    public NotFoundException() {
        super("Não encontrado");
    }
}
