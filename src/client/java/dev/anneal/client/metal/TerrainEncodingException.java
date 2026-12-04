package dev.anneal.client.metal;

/** A terrain failure whose native encoder has been closed and the game pass restored. */
public final class TerrainEncodingException extends RuntimeException {
    public TerrainEncodingException(String message){super(message);}
}
