package com.angelitot.chasqui.api;

/** Un problema de validación de un campo concreto de la petición. */
public record FieldError(String field, String message) {}
