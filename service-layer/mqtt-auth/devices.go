package main

import (
	"context"
	"errors"

	"github.com/redis/go-redis/v9"
)

// RedisDevices reads the access projection the govApi keeps in the streams Redis (access:device:{id})
type RedisDevices struct{ rdb *redis.Client }

// Missing key = not registered; revoked=true = revoked; a Redis error is returned, never read as a refusal
func (d *RedisDevices) MayConnect(ctx context.Context, deviceID string) (bool, error) {
	revoked, err := d.rdb.HGet(ctx, "access:device:"+deviceID, "revoked").Result()
	if errors.Is(err, redis.Nil) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return revoked == "false", nil
}
