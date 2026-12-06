package com.eric.dataaccess.web;

// Error body of every route: a stable code and a message for people
public record ApiError(String error, String message) {}
