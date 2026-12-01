package io.github.landwarderer.futon.sync.crypto

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SyncCryptoModule {

	@Binds
	@Singleton
	abstract fun bindArgon2KeyDeriver(impl: Argon2KtKeyDeriver): Argon2KeyDeriver
}
