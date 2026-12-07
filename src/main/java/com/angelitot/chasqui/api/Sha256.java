package com.angelitot.chasqui.api;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-256 con una API corta; el algoritmo siempre existe en la JVM. */
public final class Sha256 {

  private Sha256() {}

  public static byte[] of(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 no disponible", e);
    }
  }
}
