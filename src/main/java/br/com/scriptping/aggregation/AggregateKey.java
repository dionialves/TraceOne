package br.com.scriptping.aggregation;

import java.io.Serializable;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Embedded;

@Embeddable
record AggregateKey(
    @Embedded HostTarget endpoint,
    long resolution,
    @Column(name = "bucket_at") long bucketAt
) implements Serializable {}
