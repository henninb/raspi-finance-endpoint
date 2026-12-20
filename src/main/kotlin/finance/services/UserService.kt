package finance.services

import finance.configurations.ResilienceComponents
import finance.domain.User
import finance.repositories.UserRepository
import jakarta.validation.Validator
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import java.util.Optional

@Service
class UserService
    constructor(
        private val userRepository: UserRepository,
        private val passwordEncoder: PasswordEncoder,
        meterService: MeterService,
        validator: Validator,
        resilienceComponents: ResilienceComponents,
    ) : BaseService(meterService, validator, resilienceComponents) {
        fun signIn(user: User): Optional<User> {
            // Retrieve the user by username
            val userOptional = userRepository.findByUsername(user.username)

            // Always perform password check to prevent timing attacks
            val dbUser =
                userOptional.orElse(
                    User().apply {
                        password = DUMMY_BCRYPT_HASH
                    },
                )

            // Always perform password check regardless of user existence
            val passwordMatches = passwordEncoder.matches(user.password, dbUser.password)

            return if (userOptional.isPresent && passwordMatches) {
                userOptional
            } else {
                Optional.empty()
            }
        }

        fun signUp(user: User): User {
            // Check if the username is already taken
            if (userRepository.findByUsername(user.username).isPresent) {
                throw IllegalArgumentException("Username already exists")
            }

            // Hash the raw password securely using BCrypt
            val hashedPassword = passwordEncoder.encode(user.password)
            user.password = hashedPassword ?: throw IllegalStateException("Password encoding failed")
            return userRepository.saveAndFlush(user)
        }

        companion object {
            // Must be a well-formed BCrypt hash at the same cost as real hashes (default 10).
            // A malformed value makes BCryptPasswordEncoder.matches() return false without
            // hashing, which reintroduces the timing side channel for unknown usernames.
            const val DUMMY_BCRYPT_HASH = "\$2a\$10\$qDW6qOBldYXu2ic9YqOM1uh3kpQZ8SnHjVFSe90zAC/9lun3DhQ92"
        }

        fun findUserByUsername(username: String): User? =
            userRepository
                .findByUsername(username)
                .orElse(null)
                ?.apply { password = "" }
    }
